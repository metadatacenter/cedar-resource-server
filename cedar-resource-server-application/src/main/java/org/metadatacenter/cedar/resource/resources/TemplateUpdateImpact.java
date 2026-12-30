package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.Response;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.deltafinder.InstanceValidityComparison;
import org.metadatacenter.cedar.deltafinder.TemplateUpdateComparison;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarTemplateInstanceId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.TemplateUpdateQuery;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What an update of a template would mean for the instances based on it. The update check reports it, and the
 * template PUT refuses by it, so the two cannot give a caller different answers.
 *
 * <p>Every instance counts, whether or not the caller can read it. An instance the caller cannot read is reported
 * as a number and nothing else.
 *
 * @param comparison what the update changes, or null when the artifact library could not compare the documents
 * @param validity   how the stored instances fare under the rewritten schema, or null when that was not asked
 */
record TemplateUpdateImpact(Dependents dependents, @Nullable TemplateUpdateComparison comparison,
                            @Nullable InstanceValidityComparison validity) {

  static final String NUMBER_OF_INSTANCES = "numberOfInstances";
  static final String NUMBER_OF_READABLE_INSTANCES = "numberOfReadableInstances";
  static final String NUMBER_OF_HIDDEN_INSTANCES = "numberOfHiddenInstances";

  /** The most instances one request validates. A template with more keeps its stored schema or takes a new version. */
  static final int MAX_VALIDATED_INSTANCES = 1000;
  private static final long VALIDATION_TIME_LIMIT = Duration.ofSeconds(10).toNanos();

  private static final Logger log = LoggerFactory.getLogger(TemplateUpdateImpact.class);

  /** How many instances a template has, and how many of them the caller can read. */
  record Dependents(long total, long readable) {

    static Dependents of(FolderServiceSession callerFolders, CedarTemplateId templateId) {
      long total = callerFolders.getNumberOfInstances(templateId);
      long readable = total == 0 ? 0
          : callerFolders.searchIsBasedOnCount(List.of(CedarResourceType.INSTANCE), templateId);
      // An instance created between the two counts can be in the second alone.
      return new Dependents(Math.max(total, readable), readable);
    }

    long hidden() {
      return total - readable;
    }

    void describe(Map<String, Object> answer) {
      answer.put(NUMBER_OF_INSTANCES, total);
      answer.put(NUMBER_OF_READABLE_INSTANCES, readable);
      answer.put(NUMBER_OF_HIDDEN_INSTANCES, hidden());
    }
  }

  /** Reads dependents under the server's own identity, since the caller may not be able to read them all. */
  record InstanceSource(CedarConfig cedarConfig, CedarRequestContext serviceContext, FolderServiceSession folders) {
  }

  /**
   * Judges an update of a template that has instances. When the described template is the same and only the
   * stored JSON Schema would be rewritten, the instances themselves decide. Most rewrites of an older schema leave
   * every one of them valid, and only validating them shows which do not.
   */
  static TemplateUpdateImpact assess(Dependents dependents, TemplateUpdateComparison comparison, ObjectNode stored,
                                     ObjectNode proposed, CedarTemplateId templateId, InstanceSource source) {
    InstanceValidityComparison validity = null;
    if (!comparison.templateChanges() && comparison.storedSchemaChanges()) {
      validity = validity(dependents, stored, proposed, templateId, source);
    }
    return new TemplateUpdateImpact(dependents, comparison, validity);
  }

  boolean canBeUpdated() {
    if (dependents.total() == 0) return true;
    if (comparison == null || comparison.templateChanges()) return false;
    return !comparison.storedSchemaChanges() || (validity != null && validity.allUnaffected());
  }

  private static InstanceValidityComparison validity(Dependents dependents, ObjectNode stored, ObjectNode proposed,
                                                     CedarTemplateId templateId, InstanceSource source) {
    InstanceValidityComparison validity = new InstanceValidityComparison(stored, proposed);
    if (dependents.total() > MAX_VALIDATED_INSTANCES) {
      validity.addUnverified(dependents.total());
      return validity;
    }
    long started = System.nanoTime();
    List<FolderServerResourceExtract> instances = source.folders().searchIsBasedOn(
        List.of(CedarResourceType.INSTANCE), templateId, MAX_VALIDATED_INSTANCES + 1, 0, List.of("name"));
    // An instance the listing leaves out has had no verdict.
    validity.addUnverified(Math.max(0, dependents.total() - instances.size()));
    int judged = 0;
    for (FolderServerResourceExtract instance : instances) {
      if (System.nanoTime() - started > VALIDATION_TIME_LIMIT) {
        validity.addUnverified(instances.size() - judged);
        break;
      }
      judged++;
      JsonNode document = read(source, instance.getId(), templateId);
      if (document == null) {
        validity.addUnverified(1);
      } else {
        validity.add(document);
      }
    }
    return validity;
  }

  private static @Nullable JsonNode read(InstanceSource source, String instanceId, CedarTemplateId templateId) {
    String url = source.cedarConfig().getMicroserviceUrlUtil().getArtifact()
        .getArtifactTypeWithId(CedarResourceType.INSTANCE, CedarTemplateInstanceId.build(instanceId));
    try (ClassicHttpResponse answer = new ArtifactServiceClient(source.cedarConfig())
        .get(url, source.serviceContext())) {
      if (answer.getCode() != HttpStatus.SC_OK || answer.getEntity() == null) {
        return null;
      }
      JsonNode document =
          JsonMapper.STRICT_MAPPER.readTree(EntityUtils.toString(answer.getEntity(), StandardCharsets.UTF_8));
      return templateId.getId().equals(document.path(ModelNodeNames.SCHEMA_IS_BASED_ON).asText()) ? document : null;
    } catch (IOException | CedarException | org.apache.hc.core5.http.ParseException e) {
      log.warn("Could not read instance {} to judge an update of its template", instanceId, e);
      return null;
    }
  }

  /** The impact as the properties the update check answers with and the refusal carries. */
  Map<String, Object> describe() {
    Map<String, Object> answer = new LinkedHashMap<>();
    dependents.describe(answer);
    if (comparison != null) {
      answer.put("destructiveChanges", comparison.destructiveChanges());
      answer.put("nonDestructiveChanges", comparison.nonDestructiveChanges());
      answer.put("storedSchemaChanges", comparison.storedSchemaChanges());
    }
    if (validity != null) {
      answer.put("invalidatedInstances", validity.invalidated());
      answer.put("unverifiedInstances", validity.unverified());
    }
    return answer;
  }

  /** The refusal of an update that its instances prevent. */
  Response refusal(CedarTemplateId templateId) {
    return conflict(templateId, "The template has instances and this update changes the schema they are validated "
        + "against. Publish the template and apply the change to a new draft, or repeat the request with "
        + TemplateUpdateQuery.ALLOW_BREAKING_UPDATE + "=true to change the existing fields in place");
  }

  /**
   * The refusal of an update the artifact server would not store because instances reference the template. It
   * refuses to add, remove or replace children whatever the caller allows.
   */
  Response refusalByArtifactServer(CedarTemplateId templateId, boolean allowBreakingUpdate) {
    return conflict(templateId, allowBreakingUpdate
        ? "Instances reference the template, so its children cannot be added, removed or replaced, and "
            + TemplateUpdateQuery.ALLOW_BREAKING_UPDATE + " does not permit it. Publish the template and apply the "
            + "change to a new draft"
        : "Instances reference the template and this update changes the schema they are validated against. Publish "
            + "the template and apply the change to a new draft");
  }

  private Response conflict(CedarTemplateId templateId, String message) {
    CedarResponse.CedarResponseBuilder refusal = CedarResponse.conflict()
        .id(templateId)
        .errorKey(CedarErrorKey.TEMPLATE_NOT_UPDATED)
        .errorReasonKey(CedarErrorReasonKey.TEMPLATE_REFERENCED_IN_INSTANCES)
        .message(message);
    describe().forEach(refusal::parameter);
    return refusal.build();
  }
}
