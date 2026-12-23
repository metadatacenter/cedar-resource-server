package org.metadatacenter.cedar.resource.resources;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;
import org.metadatacenter.cedar.deltafinder.DeltaFinder;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.artifact.ArtifactServerUtil;
import org.metadatacenter.cedar.resource.model.InclusionSubgraphUpdateOutcome;
import org.metadatacenter.cedar.resource.model.InclusionSubgraphUpdateReport;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.CedarTypedSchemaArtifactId;
import org.metadatacenter.model.request.inclusionsubgraph.InclusionSubgraphRequest;
import org.metadatacenter.model.request.inclusionsubgraph.InclusionSubgraphResponse;
import org.metadatacenter.model.request.inclusionsubgraph.InclusionSubgraphTodoElement;
import org.metadatacenter.model.request.inclusionsubgraph.InclusionSubgraphTodoList;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.InclusionSubgraphServiceSession;
import org.metadatacenter.server.cache.user.ProvenanceNameUtil;
import org.metadatacenter.server.search.util.InclusionSubgraphUtil;
import org.metadatacenter.util.CedarResourceTypeUtil;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import org.jspecify.annotations.Nullable;

@Path("/")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Command")
@SecurityRequirement(name = "api_key")
public class CommandInclusionSubgraphResource extends AbstractResourceServerResource {

  private static final Logger log = LoggerFactory.getLogger(CommandInclusionSubgraphResource.class);

  public CommandInclusionSubgraphResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @POST
  @Timed
  @Path("/inclusion-subgraphs/query")
  @Operation(summary = "Preview the inclusion subgraph of an artifact", description = "Build a preview of the tree of artifacts affected by a change to the given artifact, without "
          + "applying any update.")
  @RequestBody(description = "The artifact that changed, and the elements and templates to consider", required = true,
      content = @Content(schema = @Schema(implementation = InclusionSubgraphRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The tree of affected artifacts",
          content = @Content(schema = @Schema(implementation = InclusionSubgraphResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response previewInclusionSubgraph() throws CedarException, IOException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    InclusionSubgraphRequest treeRequest = c.request().getRequestBody().convert(InclusionSubgraphRequest.class);
    if (treeRequest == null) {
      return CedarResponse.badRequest().message("The request body must be a JSON object").build();
    }

    normalizeSelectors(treeRequest);
    String id = treeRequest.getId();
    if (id == null) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("@id not provided for the inclusion subgraph request")
          .build();
    }
    CedarTypedSchemaArtifactId aid = CedarResourceTypeUtil.buildTypedArtifactId(id);
    if (aid == null) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("@id is not a schema artifact id: " + id)
          .build();
    }

    userMustHaveCapabilityOnArtifact(c, aid, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.READ_RESOURCE);

    InclusionSubgraphServiceSession inclusionSubgraphSession = dataServices.getInclusionSubgraphServiceSession(c);

    InclusionSubgraphResponse treeResponse = InclusionSubgraphUtil.buildAffectedTree(treeRequest, inclusionSubgraphSession);

    ProvenanceNameUtil.addProvenanceDisplayNames(treeResponse);

    return Response.ok(treeResponse).build();
  }

  @Consumes(MediaType.APPLICATION_JSON)
  public Response updateInclusionSubgraph() throws CedarException, IOException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    InclusionSubgraphRequest treeRequest = c.request().getRequestBody().convert(InclusionSubgraphRequest.class);
    if (treeRequest == null) {
      return CedarResponse.badRequest().message("The request body must be a JSON object").build();
    }

    normalizeSelectors(treeRequest);
    String id = treeRequest.getId();
    if (id == null) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("@id not provided for the inclusion subgraph request")
          .build();
    }
    CedarTypedSchemaArtifactId aid = CedarResourceTypeUtil.buildTypedArtifactId(id);
    if (aid == null) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("@id is not a schema artifact id: " + id)
          .build();
    }

    userMustHaveCapabilityOnArtifact(c, aid, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.READ_RESOURCE);

    InclusionSubgraphServiceSession inclusionSubgraphSession = dataServices.getInclusionSubgraphServiceSession(c);

    InclusionSubgraphResponse treeResponse = InclusionSubgraphUtil.buildAffectedTree(treeRequest, inclusionSubgraphSession);

    InclusionSubgraphTodoList todoList = InclusionSubgraphUtil.updateResources(treeResponse);

    // Every target is admitted before any target is written. Propagation is not transactional, so a
    // check interleaved with the writes would leave the tree half-propagated on the first refusal, and a
    // partly propagated tree is worse to unpick than one that was never touched.
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    for (InclusionSubgraphTodoElement todo : todoList.getTodoList()) {
      CedarTypedSchemaArtifactId targetArtifactId = CedarResourceTypeUtil.buildTypedArtifactId(todo.getTargetId());
      if (targetArtifactId == null) {
        return CedarResponse.badRequest()
            .errorKey(CedarErrorKey.INVALID_DATA)
            .message("The target is not an artifact id: " + todo.getTargetId())
            .build();
      }
      userMustHaveCapabilityOnArtifact(c, targetArtifactId, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.UPDATE_RESOURCE);

      // Publication fixes an artifact's content, and propagation writes that content. The check the
      // ordinary artifact PUT makes is on that path alone, and these writes go straight to the artifact
      // server, so a published target would otherwise be rewritten under the version it was released as.
      FolderServerArtifact target = folderSession.findArtifactById(targetArtifactId);
      if (target instanceof FolderServerSchemaArtifact schemaArtifact
          && schemaArtifact.getPublicationStatus() == BiboStatus.PUBLISHED) {
        return CedarResponse.badRequest()
            .errorKey(CedarErrorKey.PUBLISHED_ARTIFACT_CAN_NOT_BE_CHANGED)
            .message("Cannot propagate this change into a published artifact. Create a new version of it "
                + "before applying the updated element or field. No propagation targets were updated.")
            .parameter("name", target.getName())
            .parameter("targetId", todo.getTargetId())
            .build();
      }
    }

    List<InclusionSubgraphUpdateOutcome> outcomes = new ArrayList<>();
    List<PreparedUpdate> prepared = new ArrayList<>();
    Map<String, JsonNode> proposed = new HashMap<>();
    for (InclusionSubgraphTodoElement todo : todoList.getTodoList()) {
      CedarTypedSchemaArtifactId sourceArtifactId = CedarResourceTypeUtil.buildTypedArtifactId(todo.getSourceId());
      // A source is the requested artifact, which the read check above found, or an artifact the graph
      // reached from it.
      if (sourceArtifactId == null) {
        throw new IllegalStateException("The source is not an artifact id: " + todo.getSourceId());
      }
      // Every target was checked to be an artifact id before anything was written.
      CedarTypedSchemaArtifactId targetArtifactId = CedarResourceTypeUtil.buildTypedArtifactId(todo.getTargetId());
      if (targetArtifactId == null) {
        throw new IllegalStateException("The target is not an artifact id: " + todo.getTargetId());
      }

      String sourceArtifact = ArtifactServerUtil.getSchemaArtifactFromArtifactServer(sourceArtifactId.getType(), sourceArtifactId, c, cedarConfig, null);
      var targetArtifactContent = ArtifactServerUtil.getSchemaArtifactWithEtagFromArtifactServer(
          targetArtifactId.getType(), targetArtifactId, c, cedarConfig, null);
      String targetArtifact = targetArtifactContent.content();
      JsonNode sourceJsonNode = proposed.containsKey(todo.getSourceId())
          ? proposed.get(todo.getSourceId()).deepCopy() : JsonMapper.STRICT_MAPPER.readTree(sourceArtifact);
      JsonNode storedTarget = JsonMapper.STRICT_MAPPER.readTree(targetArtifact);
      // Publication may commit after graph preflight. This body and its ETag are one snapshot;
      // a later publication changes that ETag and is refused by the conditional write below.
      if (BiboStatus.PUBLISHED.getValue().equals(storedTarget.path("bibo:status").asText())) {
        return CedarResponse.badRequest().errorKey(CedarErrorKey.PUBLISHED_ARTIFACT_CAN_NOT_BE_CHANGED)
            .message("A propagation target was published. No propagation targets were updated.")
            .parameter("targetId", todo.getTargetId()).build();
      }
      JsonNode targetJsonNode = proposed.containsKey(todo.getTargetId())
          ? proposed.get(todo.getTargetId()).deepCopy() : storedTarget.deepCopy();

      // The graph said the target includes the source, but the content is what gets written. When the
      // two disagree, writing the target back unchanged would bump its provenance for no change at all.
      if (!InclusionSubgraphUtil.updateSubdocumentByAtId(targetJsonNode, todo.getSourceId(), sourceJsonNode)) {
        log.warn("Artifact {} does not contain {}, though the graph says it includes it; nothing was written",
            todo.getTargetId(), todo.getSourceId());
        outcomes.add(InclusionSubgraphUpdateOutcome.unchanged(todo.getSourceId(), todo.getTargetId()));
        continue;
      }
      if (targetJsonNode instanceof com.fasterxml.jackson.databind.node.ObjectNode targetObj
          && SchemaBindingWrite.bound(targetObj)) {
        targetObj.put(org.metadatacenter.model.ModelNodeNames.SCHEMA_ORG_SCHEMA_VERSION,
            org.metadatacenter.model.ModelNodeNames.VALUE_CONSTRAINT_MODEL_VERSION);
      }
      if (SchemaBindingWrite.bound(targetJsonNode) || SchemaBindingWrite.bound(storedTarget)) {
        try {
          bindingWrite(c).prepare(targetArtifactId.getType(),
              JsonMapper.STRICT_MAPPER.writeValueAsString(targetJsonNode), false,
              cedarConfig.getValueConstraintFeatures().isBindingWrites(),
              storedTarget instanceof com.fasterxml.jackson.databind.node.ObjectNode before ? before : null);
        } catch (SchemaBindingWrite.Refusal refusal) {
          return refusal.response;
        }
      }
      if (targetArtifactId.getType() == CedarResourceType.TEMPLATE) {
        long instances = folderSession.getNumberOfInstances(CedarTemplateId.build(todo.getTargetId()));
        if (requiresNewVersion(instances, storedTarget, targetJsonNode)) {
          return CedarResponse.badRequest()
              .errorKey(CedarErrorKey.INVALID_DATA)
              .message("Cannot propagate this change into a template with existing instances. "
                  + "Create a new template version before applying the updated element or field. "
                  + "No propagation targets were updated.")
              .parameter("templateId", todo.getTargetId())
              .parameter("numberOfInstances", instances)
              .build();
        }
      }
      proposed.put(todo.getTargetId(), targetJsonNode);
      boolean structuralTemplateChange = targetArtifactId.getType() == CedarResourceType.TEMPLATE
          && requiresNewVersion(1, storedTarget, targetJsonNode);
      prepared.add(new PreparedUpdate(todo, targetArtifactId, targetJsonNode, targetArtifactContent.etag(), structuralTemplateChange, targetArtifactContent.content()));
    }

    // Preflight the complete proposed graph before the first write, including changes through elements.
    for (PreparedUpdate update : prepared) {
      InclusionSubgraphTodoElement todo = update.todo();
      CedarTypedSchemaArtifactId targetArtifactId = update.targetId();
      JsonNode targetJsonNode = update.document();
      String newTargetContent = JsonMapper.STRICT_MAPPER.writeValueAsString(targetJsonNode);

      String bindingQuery = SchemaBindingWrite.bound(targetJsonNode)
          ? org.metadatacenter.util.http.ValueConstraintQuery.RESOLVE + "=true" : null;
      Response putResponse = ArtifactServerUtil.putSchemaArtifactToArtifactServer(targetArtifactId.getType(),
          targetArtifactId, c, newTargetContent, cedarConfig, update.etag(), update.requireNoInstances(), bindingQuery);
      int putStatus = putResponse.getStatus();
      if (putStatus >= 400) {
        log.error("The artifact server refused the propagation of {} into {} with status {}",
            todo.getSourceId(), todo.getTargetId(), putStatus);
        outcomes.add(InclusionSubgraphUpdateOutcome.failed(todo.getSourceId(), todo.getTargetId(), putStatus,
            putResponse.getEntity() instanceof JsonNode answer ? answer : null));
        continue;
      }

      applyArtifactUpdateSideEffects(c, targetArtifactId, targetJsonNode, update.preImage(),
          putResponse.getHeaderString(jakarta.ws.rs.core.HttpHeaders.ETAG), putResponse.getEntity());
      outcomes.add(InclusionSubgraphUpdateOutcome.updated(todo.getSourceId(), todo.getTargetId(), putStatus));
    }

    ProvenanceNameUtil.addProvenanceDisplayNames(treeResponse);

    InclusionSubgraphUpdateReport report = new InclusionSubgraphUpdateReport(treeResponse, outcomes);
    if (report.isComplete()) {
      return Response.ok(report).build();
    }
    // A refused write is the artifact server's answer, not the caller's mistake, so it reports as a bad
    // gateway. The shared error body carries the report, as it carries a validation refusal's findings,
    // and the report's per-target outcomes say which writes landed.
    long refused = outcomes.stream()
        .filter(outcome -> outcome.getStatus() == InclusionSubgraphUpdateOutcome.Status.FAILED).count();
    return CedarResponse.badGateway()
        .errorKey(CedarErrorKey.UPSTREAM_SERVER_ERROR)
        .message("The artifact server refused " + refused + " of " + prepared.size() + " propagation writes. "
            + "The report lists what became of each target.")
        .object("report", report)
        .build();
  }

  public static final String UNAUTHORIZED = "The request carries no valid credentials";
  public static final String NOT_ACCEPTABLE = "The request does not accept a JSON response";
  public static final String RATE_LIMITED = "The deployment limits each user's request rate, and the caller "
      + "exceeded it";
  public static final String INTERNAL_ERROR = "Internal server error";
  public static final String UNAVAILABLE = "The graph database, the artifact server or another service the "
      + "request depends on is unavailable";

  static boolean requiresNewVersion(long instances, JsonNode stored, JsonNode proposed) {
    if (instances == 0) return false;
    JsonArtifactReader reader = new JsonArtifactReader();
    var delta = new DeltaFinder().findDelta(
        reader.readTemplateSchemaArtifact((ObjectNode) stored),
        reader.readTemplateSchemaArtifact((ObjectNode) proposed));
    return !delta.getDestructiveChanges().isEmpty() || !delta.getNonDestructiveChanges().isEmpty();
  }

  private void normalizeSelectors(InclusionSubgraphRequest request) throws CedarBadRequestException {
    if (request.getId() != null) request.setId(linkedDataUtil.resolveResourceId(request.getId()));
    request.setElements(normalizeElements(request.getElements()));
    request.setTemplates(normalizeKeys(request.getTemplates(), CedarResourceType.TEMPLATE));
  }

  private @Nullable Map<String, org.metadatacenter.model.request.inclusionsubgraph.InclusionSubgraphElement> normalizeElements(
      @Nullable Map<String, org.metadatacenter.model.request.inclusionsubgraph.InclusionSubgraphElement> elements)
      throws CedarBadRequestException {
    var resolved = normalizeKeys(elements, CedarResourceType.ELEMENT);
    if (resolved != null) for (var element : resolved.values()) {
      if (element != null) {
        element.setElements(normalizeElements(element.getElements()));
        element.setTemplates(normalizeKeys(element.getTemplates(), CedarResourceType.TEMPLATE));
      }
    }
    return resolved;
  }

  /**
   * The selectors keyed by the identifiers they resolve to. Two selectors that name one artifact are
   * refused in the shared error body, with the message naming the second. A BadRequestException
   * without an entity reached the client as a 400 whose body carried no message.
   */
  private <T> @Nullable Map<String, T> normalizeKeys(@Nullable Map<String, T> selectors, CedarResourceType type)
      throws CedarBadRequestException {
    if (selectors == null) return null;
    Map<String, T> resolved = new java.util.LinkedHashMap<>();
    for (Map.Entry<String, T> selector : selectors.entrySet()) {
      String id = linkedDataUtil.resolveResourceId(type, selector.getKey());
      if (resolved.containsKey(id)) {
        throw new CedarBadRequestException(new CedarErrorPack()
            .message("Duplicate resource selector: " + selector.getKey()));
      }
      resolved.put(id, selector.getValue());
    }
    return resolved;
  }

  private record PreparedUpdate(InclusionSubgraphTodoElement todo, CedarTypedSchemaArtifactId targetId,
                                JsonNode document, @Nullable String etag, boolean requireNoInstances, @Nullable String preImage) { }
}
