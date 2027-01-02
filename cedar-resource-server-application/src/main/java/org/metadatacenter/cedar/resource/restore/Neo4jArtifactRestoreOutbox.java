package org.metadatacenter.cedar.resource.restore;

import org.metadatacenter.server.neo4j.ArtifactRestoreTransaction;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.neo4j.GraphTransactionTimeouts;
import org.metadatacenter.server.neo4j.Neo4jDrivers;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.neo4j.driver.Transaction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A durable record that one artifact is ahead of the graph and has to be put back.
 *
 * <p>The record is written before the graph update is attempted, so the compensation survives the
 * process: the window it closes is an artifact written, a graph update not yet committed, and a
 * server that stops in between. Nothing in the request can close that window, because the thing
 * that would do the compensating is what died.
 *
 * <p>It is kept separate from the artifact's own graph node for the same reason the deletion outbox
 * is: a failed graph update is exactly the case where that node cannot be relied on to carry
 * anything.
 */
public final class Neo4jArtifactRestoreOutbox implements AutoCloseable {

  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Neo4jArtifactRestoreOutbox.class);
  private static final String LABEL = "CedarArtifactRestoreOutbox";
  private static final String JOB_PROJECTION = "e.jobId AS jobId, e.resourceId AS resourceId, "
      + "e.resourceType AS resourceType, e.preImage AS preImage, "
      + "e.conditionEtag AS conditionEtag, e.verbatim AS verbatim, e.transition AS transition";

  private final Driver driver;
  private final long initialDelayMillis;

  public Neo4jArtifactRestoreOutbox(CedarConfig cedarConfig) {
    driver = Neo4jDrivers.open(cedarConfig);
    initialDelayMillis = 30_000;
    ensureConstraint();
  }

  Neo4jArtifactRestoreOutbox(Driver driver, long initialDelayMillis) {
    this.driver = driver;
    this.initialDelayMillis = initialDelayMillis;
    ensureConstraint();
  }

  private void ensureConstraint() {
    try (Session session = driver.session()) {
      session.run("CREATE CONSTRAINT cedar_artifact_restore_resource IF NOT EXISTS "
          + "FOR (e:" + LABEL + ") REQUIRE e.resourceId IS UNIQUE", GraphTransactionTimeouts.longRunning()).consume();
      session.run("CREATE CONSTRAINT cedar_artifact_restore_lock_resource IF NOT EXISTS "
          + "FOR (m:CedarArtifactRestoreLock) REQUIRE m.resourceId IS UNIQUE", GraphTransactionTimeouts.longRunning()).consume();
      session.run("CREATE CONSTRAINT cedar_artifact_restore_outcome_job IF NOT EXISTS "
          + "FOR (o:CedarArtifactRestoreOutcome) REQUIRE o.jobId IS UNIQUE", GraphTransactionTimeouts.longRunning()).consume();
      session.run("MATCH (o:CedarArtifactRestoreOutcome) WHERE o.createdAt < timestamp() - 86400000 "
          + "DELETE o", GraphTransactionTimeouts.longRunning()).consume();
      session.run("MATCH (e:" + LABEL + ") WHERE e.protocolVersion IS NULL "
          + "SET e.parked = true, e.parkedReason = 'Legacy job: graph completion is unknown'", GraphTransactionTimeouts.longRunning()).consume();
    }
  }

  /**
   * Records that this artifact may need putting back, and returns the job that would do it.
   *
   * <p>One job per artifact. Where one is already outstanding, the stored pre-image stays as it is
   * and only the condition advances: see {@link ArtifactRestoreJob} for why those two go different
   * ways.
   *
   * <p>The first attempt is deferred, because the request that recorded this job is about to try
   * the same thing itself and will remove the job if it succeeds. The relay is what happens when
   * that request never got the chance.
   */
  public ArtifactRestoreJob prepare(String resourceId,
                                    CedarResourceType resourceType,
                                    String preImage,
                                    String conditionEtag,
                                    boolean verbatim) {
    return prepare(resourceId, resourceType, preImage, conditionEtag, verbatim, null);
  }

  public ArtifactRestoreJob prepare(String resourceId,
                                    CedarResourceType resourceType,
                                    String preImage,
                                    String conditionEtag,
                                    boolean verbatim,
                                    @Nullable String transition) {
    long revision = contentRevision(conditionEtag);
    String query = "MERGE (e:" + LABEL + " {resourceId: $resourceId}) "
        + "ON CREATE SET e.jobId = $jobId, e.resourceType = $resourceType, e.preImage = $preImage, "
        + "e.conditionEtag = $conditionEtag, e.verbatim = $verbatim, e.transition = $transition, e.createdAt = timestamp(), "
        + "e.protocolVersion = 2, e.nextAttemptAt = timestamp() + $initialDelayMillis "
        + "ON MATCH SET e.jobId = $jobId, e.restoreStarted = false, e.requestFinished = false, e.parked = false, e.attempts = 0, e.conditionEtag = $conditionEtag, e.verbatim = $verbatim, e.transition = $transition, "
        + "e.protocolVersion = 2, e.nextAttemptAt = timestamp() + $initialDelayMillis "
        + "RETURN " + JOB_PROJECTION;
    Map<String, Object> parameters = new HashMap<>();
    parameters.put("jobId", UUID.randomUUID().toString());
    parameters.put("resourceId", resourceId);
    parameters.put("resourceType", resourceType.getValue());
    parameters.put("preImage", preImage);
    parameters.put("conditionEtag", conditionEtag);
    parameters.put("verbatim", verbatim);
    parameters.put("transition", transition);
    parameters.put("initialDelayMillis", initialDelayMillis);
    try (Session session = driver.session()) {
      return session.writeTransaction(tx -> {
        ArtifactRestoreTransaction.lockResource(tx, resourceId);
        var existing = tx.run("MATCH (e:" + LABEL + " {resourceId: $resourceId}) "
            + "RETURN e.protocolVersion AS version, e.conditionEtag AS etag",
            Map.of("resourceId", resourceId));
        long previousRevision = tx.run("MATCH (m:CedarArtifactRestoreLock {resourceId: $resourceId}) "
            + "RETURN coalesce(m.highestPreparedRevision, -1) AS revision", Map.of("resourceId", resourceId))
            .single().get("revision").asLong();
        if (existing.hasNext()) {
          var pending = existing.single();
          if (pending.get("version").asInt(0) != 2) {
            throw new IllegalStateException("A legacy restore needs inspection before preparing another: " + resourceId);
          }
          String pendingEtag = pending.get("etag").asString();
          previousRevision = Math.max(previousRevision, contentRevision(pendingEtag));
        }
        if (revision <= previousRevision) {
          // The stable lock keeps this high-water mark after the newer job has completed. HTTP
          // responses can arrive out of order even when no two prepared jobs ever overlap.
          tx.run("MERGE (o:CedarArtifactRestoreOutcome {jobId: $jobId}) "
              + "SET o.resourceId = $resourceId, o.createdAt = timestamp(), o.state = 'SUPERSEDED'",
              parameters).consume();
          return new ArtifactRestoreJob((String) parameters.get("jobId"), resourceId, resourceType,
              preImage, conditionEtag, verbatim, transition);
        }
        tx.run("MATCH (m:CedarArtifactRestoreLock {resourceId: $resourceId}) "
            + "SET m.highestPreparedRevision = $revision",
            Map.of("resourceId", resourceId, "revision", revision)).consume();
        tx.run("MATCH (e:" + LABEL + " {resourceId: $resourceId}) "
            + "WITH e WHERE coalesce(e.requestFinished, false) = false "
            + "MERGE (o:CedarArtifactRestoreOutcome {jobId: e.jobId}) "
            + "SET o.resourceId = $resourceId, o.createdAt = timestamp(), "
            + "o.state = CASE WHEN coalesce(e.restoreStarted, false) THEN 'RESTORED' ELSE 'SUPERSEDED' END",
            Map.of("resourceId", resourceId)).consume();
        return fromRecord(tx.run(query, parameters).single());
      }, GraphTransactionTimeouts.request());
    }
  }

  /**
   * The jobs due for another attempt.
   *
   * <p>The whole property map is read in one step. Neo4j is read committed rather than snapshot
   * isolated, so a {@link #remove} committing while this query runs is visible to it, and a
   * projection naming each property separately is evaluated one property at a time: a delete
   * landing between two of them returns a row whose earlier fields were read and whose later ones
   * are null. {@code properties(e)} is a single read, so a row is either a whole job or nothing
   * resembling one.
   */
  public List<ArtifactRestoreJob> pending(int limit) {
    String query = "MATCH (e:" + LABEL + ") WHERE coalesce(e.nextAttemptAt, 0) <= timestamp() "
        + "AND e.protocolVersion = 2 AND coalesce(e.parked, false) = false "
        + "WITH e ORDER BY e.createdAt, e.jobId LIMIT $limit "
        + "RETURN properties(e) AS job";
    try (Session session = driver.session()) {
      return session.readTransaction(tx -> {
        List<ArtifactRestoreJob> jobs = new ArrayList<>();
        for (Record record : tx.run(query, Map.of("limit", limit)).list()) {
          if (record.get("job").isNull()) {
            continue;
          }
          Map<String, Object> properties = record.get("job").asMap();
          if (identifiesAJob(properties)) {
            jobs.add(fromProperties(properties));
          }
        }
        return jobs;
      }, GraphTransactionTimeouts.request());
    }
  }

  private static boolean identifiesAJob(Map<String, Object> properties) {
    return properties.get("jobId") != null
        && properties.get("resourceId") != null
        && properties.get("resourceType") != null
        && properties.get("preImage") != null
        && properties.get("conditionEtag") != null;
  }

  /**
   * Defers a job to its next attempt and reports how many attempts it has now had. A caller that
   * watches that number rise towards a limit is watching a restore that repetition will not finish.
   */
  public long defer(String jobId) {
    String query = "MATCH (e:" + LABEL + " {jobId: $jobId}) "
        + "SET e.attempts = coalesce(e.attempts, 0) + 1, e.nextAttemptAt = timestamp() + $delay "
        + "RETURN e.attempts AS attempts";
    try (Session session = driver.session()) {
      return session.writeTransaction(tx -> {
        if (!ArtifactRestoreTransaction.lock(tx, jobId)) return 0L;
        Result result = tx.run(query, Map.of("jobId", jobId, "delay", 5_000));
        return result.hasNext() ? result.next().get("attempts").asLong(0L) : 0L;
      }, GraphTransactionTimeouts.request());
    }
  }

  /**
   * Stops retrying a job and records why. The job stays in the outbox, because a restore that could
   * not be made leaves the two stores disagreeing and someone has to be able to find which artifact
   * it was. {@link #pending} skips a parked job.
   */
  public void park(String jobId, String reason) {
    try (Session session = driver.session()) {
      session.writeTransaction(tx -> {
        if (!ArtifactRestoreTransaction.lock(tx, jobId)) return null;
        tx.run("MATCH (e:" + LABEL + " {jobId: $jobId}) "
                + "SET e.parked = true, e.parkedReason = $reason, e.parkedAt = timestamp()",
            Map.of("jobId", jobId, "reason", reason)).consume();
        return null;
      }, GraphTransactionTimeouts.request());
    }
  }

  /** How many restores are parked: artifacts waiting on a person rather than another attempt. */
  public long parkedCount() {
    try (Session session = driver.session()) {
      return session.readTransaction(tx -> tx.run(
              "MATCH (e:" + LABEL + ") WHERE e.parked = true RETURN count(e) AS parked")
          .single().get("parked").asLong(), GraphTransactionTimeouts.request());
    }
  }

  /**
   * Removes the locks of deleted artifacts that nothing has used for {@code unusedForMillis}.
   *
   * <p>A lock holds the highest revision prepared for its artifact, which is what turns away a save whose
   * response arrives late. An artifact can be created again under the identifier of a deleted one, so its
   * lock has to outlast any save that was in flight at the deletion. A lock with a job outstanding stays.
   *
   * <p>A lock written before the time of use was recorded counts as used now. Each removal takes the
   * node's lock and checks the time again, so a save that used the lock in between keeps it. The work
   * commits in small batches, so a save never waits long for one.
   *
   * @return how many locks were removed
   */
  public int removeUnusedLocks(long unusedForMillis) {
    try (Session session = driver.session()) {
      session.run("MATCH (m:CedarArtifactRestoreLock) WHERE m.lockedAt IS NULL "
          + "CALL (m) { SET m.lockedAt = coalesce(m.lockedAt, timestamp()) } IN TRANSACTIONS OF 1000 ROWS",
          GraphTransactionTimeouts.longRunning()).consume();
      return session.run("MATCH (m:CedarArtifactRestoreLock) WHERE m.lockedAt <= timestamp() - $unusedFor "
          + "AND NOT EXISTS { MATCH (:Artifact {_id: m.resourceId}) } "
          + "CALL (m) { SET m.lockVersion = m.lockVersion "
          + "WITH m WHERE m.lockedAt <= timestamp() - $unusedFor "
          + "AND NOT EXISTS { MATCH (:" + LABEL + " {resourceId: m.resourceId}) } "
          + "DELETE m } IN TRANSACTIONS OF 1000 ROWS",
          Map.of("unusedFor", unusedForMillis), GraphTransactionTimeouts.longRunning())
          .consume().counters().nodesDeleted();
    }
  }

  /** Hold the same node lock used by graph completion for the entire conditional HTTP restore. */
  public void restoreIfPending(ArtifactRestoreJob job, java.util.function.ToIntFunction<ArtifactRestoreJob> restore) {
    attemptRestoreIfPending(job, pending -> new Attempt(restore.applyAsInt(pending), null));
  }

  /**
   * What one put-back attempt received: the artifact server's status, and the reason to park the job
   * rather than settle or retry it, when the answer is a refusal that asking again cannot change.
   */
  public record Attempt(int status, @Nullable String parkingReason) {
  }

  /**
   * Attempts the put-back as {@link #restoreIfPending} does, and parks the job with the reason an attempt
   * names, whatever its status. A
   * template's put-back that instances now block is answered with a 412, as a put-back that lost a race
   * is, but nothing replaced the document, so the job must not be settled as one that did.
   */
  public void attemptRestoreIfPending(ArtifactRestoreJob job,
                                      java.util.function.Function<ArtifactRestoreJob, Attempt> restore) {
    try (Session session = driver.session()) {
      // Persist the decision before HTTP: even if the later transaction rolls back after an
      // uncertain response, the original graph write must never commit over a possible restore.
      boolean started = session.writeTransaction(tx -> {
        if (!ArtifactRestoreTransaction.lock(tx, job.jobId())) {
          return false;
        }
        tx.run("MATCH (e:CedarArtifactRestoreOutbox {jobId: $jobId}) SET e.restoreStarted = true",
            Map.of("jobId", job.jobId())).consume();
        return true;
      }, GraphTransactionTimeouts.request());
      if (!started) { return; }
      // The put-back is a call to another service, made while this transaction holds the job's lock.
      // A transaction function would be run again after a transient failure to commit, and the call
      // with it, so this is an explicit transaction, which the driver never replays. A job whose
      // outcome failed to commit keeps its started mark, and the relay settles it on its next pass.
      try (Transaction tx = session.beginTransaction(GraphTransactionTimeouts.aroundACall())) {
        if (!ArtifactRestoreTransaction.lock(tx, job.jobId())) {
          return;
        }
        Attempt attempt = restore.apply(job);
        int status = attempt.status();
        if (attempt.parkingReason() != null) {
          tx.run("MATCH (e:CedarArtifactRestoreOutbox {jobId: $jobId}) "
              + "SET e.attempts = coalesce(e.attempts, 0) + 1, e.parked = true, e.parkedReason = $reason, "
              + "e.parkedAt = timestamp()", Map.of("jobId", job.jobId(), "reason", attempt.parkingReason())).consume();
          log.error("Parking restore for {}: {}", job.resourceId(), attempt.parkingReason());
        } else if (status == 200 || status == 201 || status == 404 || status == 412) {
          boolean requestFinished = tx.run("MATCH (e:CedarArtifactRestoreOutbox {jobId: $jobId}) "
              + "RETURN coalesce(e.requestFinished, false) AS finished", Map.of("jobId", job.jobId()))
              .single().get("finished").asBoolean();
          if (!requestFinished) ArtifactRestoreTransaction.restored(tx, job.resourceId(), job.jobId());
          ArtifactRestoreTransaction.remove(tx, job.jobId());
          log.info("Finished restore job for {} with status {}", job.resourceId(), status);
        } else {
          var result = tx.run("MATCH (e:CedarArtifactRestoreOutbox {jobId: $jobId}) "
              + "SET e.attempts = coalesce(e.attempts, 0) + 1, e.nextAttemptAt = timestamp() + 5000 "
              + "SET e.parked = (e.attempts >= 60 OR ($status >= 400 AND $status < 500)), "
              + "e.parkedReason = $reason RETURN e.parked AS parked, e.attempts AS attempts",
              Map.of("jobId", job.jobId(), "status", status, "reason", "Restore returned " + status)).single();
          if (result.get("parked").asBoolean()) {
            log.error("Parking restore for {} after {} attempts (status {})", job.resourceId(),
                result.get("attempts").asLong(), status);
          }
        }
        tx.commit();
      }
    }
  }

  /**
   * Returns a published version to the draft it was published from, in the graph.
   *
   * <p>A command that publishes and then fails at a later step puts the publication back, and the graph
   * refuses that direction through its ordinary update, which only ever publishes. This is the one
   * transition back: the status and version the version had before, then the series' latest flags and
   * search projections recomputed from the result, as a publication recomputes them.
   *
   * <p>It is fenced like any graph completion. With a restore job, it commits only while that job is
   * still pending and not started, and removes it in the same transaction, so the document the job
   * would put back and the graph cannot both move. It also refuses a version that is no longer the
   * published one it was told of, or that a successor or a pending deletion has since claimed.
   *
   * @return whether the graph now describes the draft
   */
  public boolean returnToDraft(@Nullable String jobId, String resourceId, String publishedVersion, String draftVersion,
                               String updatedBy) {
    java.time.Instant now = java.time.Instant.now();
    Map<String, Object> parameters = new HashMap<>();
    parameters.put("id", resourceId);
    parameters.put("version", draftVersion);
    parameters.put("by", updatedBy);
    parameters.put("on", org.metadatacenter.constant.CedarConstants.xsdDateTimeFormatter.format(now));
    parameters.put("ts", now.getEpochSecond());
    try (Session session = driver.session()) {
      return session.writeTransaction(tx -> {
        org.metadatacenter.server.neo4j.VersionChainTransaction.lock(tx);
        if (jobId != null && ArtifactRestoreTransaction.graphDecision(tx, resourceId, jobId)
            != ArtifactRestoreTransaction.GraphDecision.READY) {
          return false;
        }
        Result found = tx.run("MATCH (a:Artifact {`_id`: $id}) RETURN a.bibo_status AS status, "
            + "a.pav_version AS version", Map.of("id", resourceId));
        if (!found.hasNext()) {
          return false;
        }
        Record current = found.next();
        if (!"bibo:published".equals(current.get("status").asString(null))
            || !publishedVersion.equals(current.get("version").asString(null))) {
          return false;
        }
        try {
          org.metadatacenter.server.neo4j.VersionChainTransaction.requireHead(tx, resourceId);
        } catch (org.metadatacenter.server.VersionTransitionConflictException superseded) {
          return false;
        }
        tx.run("MATCH (a:Artifact {`_id`: $id}) SET a.bibo_status = 'bibo:draft', a.pav_version = $version, "
            + "a.`oslc_modifiedBy` = $by, a.`pav_lastUpdatedOn` = $on, a.lastUpdatedOnTS = $ts", parameters).consume();
        org.metadatacenter.server.neo4j.VersionChainTransaction.reconcile(tx, resourceId);
        if (jobId != null) {
          ArtifactRestoreTransaction.remove(tx, jobId);
        }
        return true;
      }, GraphTransactionTimeouts.request());
    }
  }

  public void remove(String jobId) {
    try (Session session = driver.session()) {
      session.writeTransaction(tx -> {
        if (ArtifactRestoreTransaction.lock(tx, jobId)) ArtifactRestoreTransaction.remove(tx, jobId);
        return null;
      }, GraphTransactionTimeouts.request());
    }
  }

  /** The originating request has observed its outcome; pending compensation is untouched. */
  public void forgetOutcome(String jobId) {
    try (Session session = driver.session()) {
      session.writeTransaction(tx -> {
        if (ArtifactRestoreTransaction.lock(tx, jobId)) {
          tx.run("MATCH (e:CedarArtifactRestoreOutbox {jobId: $jobId}) SET e.requestFinished = true",
              Map.of("jobId", jobId)).consume();
        }
        tx.run("MATCH (o:CedarArtifactRestoreOutcome {jobId: $jobId}) DELETE o",
            Map.of("jobId", jobId)).consume();
        return null;
      }, GraphTransactionTimeouts.request());
    }
  }

  public long count() {
    try (Session session = driver.session()) {
      return session.readTransaction(tx -> tx.run(
          "MATCH (e:" + LABEL + ") RETURN count(e) AS pending").single().get("pending").asLong(), GraphTransactionTimeouts.request());
    }
  }

  private static ArtifactRestoreJob fromProperties(Map<String, Object> properties) {
    Object rawTransition = properties.get("transition");
    return new ArtifactRestoreJob(
        required(properties, "jobId"),
        required(properties, "resourceId"),
        resourceType(required(properties, "resourceType")),
        required(properties, "preImage"),
        required(properties, "conditionEtag"),
        Boolean.TRUE.equals(properties.get("verbatim")),
        rawTransition instanceof String value && !value.isBlank() ? value : null);
  }

  private static long contentRevision(@Nullable String etag) {
    var parsed = org.metadatacenter.util.http.RevisionPreconditionParser.parse(etag == null ? "" : etag);
    if (parsed.anyCurrentRevision() || parsed.revisions().size() != 1) {
      throw new IllegalArgumentException("The artifact write must return a numeric revision ETag");
    }
    return parsed.revisions().iterator().next();
  }

  private static ArtifactRestoreJob fromRecord(Record record) {
    String transition = record.containsKey("transition") && !record.get("transition").isNull()
        ? record.get("transition").asString() : null;
    return new ArtifactRestoreJob(
        record.get("jobId").asString(),
        record.get("resourceId").asString(),
        resourceType(record.get("resourceType").asString()),
        record.get("preImage").asString(),
        record.get("conditionEtag").asString(),
        record.get("verbatim").asBoolean(false),
        transition == null || transition.isBlank() ? null : transition);
  }

  @Override
  public void close() {
    driver.close();
  }

  /** A property every restore entry is written with. */
  private static CedarResourceType resourceType(String value) {
    CedarResourceType type = CedarResourceType.forValue(value);
    if (type == null) {
      throw new IllegalStateException("A restore outbox entry carries the unknown resource type " + value);
    }
    return type;
  }

  private static String required(Map<String, Object> properties, String key) {
    if (!(properties.get(key) instanceof String value))
      throw new IllegalStateException("A restore outbox entry carries no " + key);
    return value;
  }
}
