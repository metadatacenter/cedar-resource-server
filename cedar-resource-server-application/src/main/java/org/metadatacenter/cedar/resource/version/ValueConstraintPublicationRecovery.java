package org.metadatacenter.cedar.resource.version;

import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.ArtifactModificationProvenance;
import org.metadatacenter.server.neo4j.CypherQueryWithParameters;
import org.metadatacenter.server.neo4j.GraphTransactionTimeouts;
import org.metadatacenter.server.neo4j.VersionChainTransaction;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.neo4j.cypher.parameter.CypherParamBuilderArtifact;
import org.metadatacenter.server.neo4j.cypher.query.CypherQueryBuilderArtifact;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.json.JsonMapper;
import org.neo4j.driver.Driver;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.UUID;

/**
 * A publication may reach MongoDB before the graph transaction fails or the process stops.
 * Record its identity before sending the conditional PUT. The relay only reads the artifact
 * server. It cannot publish a draft or change the content of any revision.
 */
public final class ValueConstraintPublicationRecovery {
  private final Driver driver;

  ValueConstraintPublicationRecovery(Driver driver) {
    this.driver = driver;
  }

  public String prepare(String id, String draftTag, String version) {
    var revisions = RevisionPreconditionParser.parse(draftTag).revisions();
    if (revisions.size() != 1) throw new IllegalArgumentException("A publication needs one draft revision");
    long expected = Math.addExact(revisions.iterator().next(), 1L);
    String job = UUID.randomUUID().toString();
    try (var session = driver.session()) {
      session.writeTransaction(tx -> {
        VersionChainTransaction.lock(tx);
        tx.run("MATCH (a:ValueConstraint {_id:$id}) WHERE a.bibo_status='bibo:draft' "
            + "CREATE (j:CedarValueConstraintPublication {job:$job, resourceId:$id, version:$version, "
            + "revision:$expected, draftVersion:a.pav_version, graphId:elementId(a), due:timestamp()+120000}) "
            + "RETURN j.job", Map.of("job", job, "id", id, "version", version, "expected", expected)).single();
        return null;
      }, GraphTransactionTimeouts.request());
    }
    return job;
  }

  /** Losing the acknowledgement is harmless. A later pass sees the graph has already advanced. */
  public void discard(String job) {
    try (var session = driver.session()) {
      session.run("MATCH (j:CedarValueConstraintPublication {job:$job}) DELETE j",
          Map.of("job", job), GraphTransactionTimeouts.request()).consume();
    } catch (RuntimeException e) {
      LoggerFactory.getLogger(getClass()).warn("Publication acknowledgement remains pending for {}", job, e);
    }
  }

  private static final int MAX_UNLANDED_ATTEMPTS = 24;

  public void resume(CedarConfig config, CedarRequestContext context) {
    try (var session = driver.session()) {
      var jobs = session.run("MATCH (j:CedarValueConstraintPublication) WHERE j.due <= timestamp() "
          + "RETURN j.job AS job ORDER BY j.due LIMIT 10", GraphTransactionTimeouts.request())
          .list(row -> row.get("job").asString());
      for (String job : jobs) {
        try {
          reconcile(job, config, context);
        } catch (Exception e) {
          LoggerFactory.getLogger(getClass()).warn("Cannot reconcile publication {}", job, e);
        }
      }
    }
  }

  /** Claim briefly, then leave the lifecycle lock before the HTTP read. */
  private void reconcile(String job, CedarConfig config, CedarRequestContext context) throws Exception {
    try (var session = driver.session()) {
      var row = session.writeTransaction(tx -> {
        VersionChainTransaction.lock(tx);
        var result = tx.run("MATCH (j:CedarValueConstraintPublication {job:$job}) "
            + "WHERE j.due <= timestamp() SET j.attempts=coalesce(j.attempts,0)+1, "
            + "j.due=timestamp()+CASE WHEN j.attempts >= 5 THEN 3600000 ELSE 120000 END "
            + "RETURN j.resourceId AS id, j.revision AS revision, j.version AS version, j.attempts AS attempts",
            Map.of("job", job));
        return result.hasNext() ? result.single() : null;
      }, GraphTransactionTimeouts.request());
      if (row == null) return;
      String id = row.get("id").asString();
      String version = row.get("version").asString();
      long expected = row.get("revision").asLong();
      long attempts = row.get("attempts").asLong(0L);
      var aid = CedarValueConstraintId.build(id);
      String url = config.getMicroserviceUrlUtil().getArtifact().getArtifactTypeWithId(CedarResourceType.VALUE_CONSTRAINT, aid);
      ArtifactModificationProvenance provenance;
      try (var response = new ArtifactServiceClient(config).get(url, context)) {
        if (response.getCode() == 404) {
          discard(job);
          return;
        }
        if (response.getCode() != 200 || response.getFirstHeader("ETag") == null) {
          throw new IllegalStateException("Cannot establish the stored publication revision");
        }
        var revisions = RevisionPreconditionParser.parse(response.getFirstHeader("ETag").getValue()).revisions();
        if (revisions.size() != 1) throw new IllegalStateException("Expected one stored revision");
        long current = revisions.iterator().next();
        if (current < expected) {
          if (attempts >= MAX_UNLANDED_ATTEMPTS) {
            discard(job);
          }
          return; // A delayed conditional write can still land until attempts expire.
        }
        var body = JsonMapper.STRICT_MAPPER.readTree(EntityUtils.toString(response.getEntity()));
        if (current != expected || !id.equals(body.path("@id").asText())
            || !"https://schema.metadatacenter.org/core/ValueConstraint".equals(body.path("@type").asText())
            || !version.equals(body.path("pav:version").asText())
            || !BiboStatus.PUBLISHED.getValue().equals(body.path("bibo:status").asText())) {
          discard(job); // A different write won the conditional update.
          return;
        }
        provenance = ArtifactModificationProvenance.fromDocument(body);
        if (provenance.modifiedBy() == null || provenance.modifiedOn() == null) {
          throw new IllegalStateException("Missing publication provenance");
        }
      }

      session.writeTransaction(tx -> {
        VersionChainTransaction.lock(tx);
        var stillDraft = tx.run("MATCH (j:CedarValueConstraintPublication {job:$job}), (a:ValueConstraint {_id:$id}) "
            + "WHERE elementId(a)=j.graphId AND a.bibo_status='bibo:draft' AND a.pav_version=j.draftVersion "
            + "RETURN a", Map.of("job", job, "id", id));
        if (stillDraft.hasNext() && VersionChainTransaction.requirePublish(tx, id, version)) {
          var updates = Map.of(NodeProperty.VERSION, version, NodeProperty.PUBLICATION_STATUS, BiboStatus.PUBLISHED.getValue());
          var update = new CypherQueryWithParameters(CypherQueryBuilderArtifact.updateResourceById(updates),
              CypherParamBuilderArtifact.updateArtifactById(aid, updates, CedarUserId.build(provenance.modifiedBy()), provenance));
          tx.run(update.getRunnableQuery(), update.getParameterMap()).single();
          VersionChainTransaction.reconcile(tx, id);
        }
        tx.run("MATCH (j:CedarValueConstraintPublication {job:$job}) DELETE j", Map.of("job", job)).consume();
        return null;
      }, GraphTransactionTimeouts.request());
    }
  }
}
