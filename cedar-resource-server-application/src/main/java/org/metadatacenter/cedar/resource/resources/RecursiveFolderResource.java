package org.metadatacenter.cedar.resource.resources;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Response;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.cedar.resource.deletion.RecursiveFolderDeletion;
import org.metadatacenter.cedar.resource.deletion.RecursiveFolderDeletion.*;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.*;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.*;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.util.http.*;
import org.metadatacenter.util.json.JsonMapper;
import java.util.*;
import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import org.jspecify.annotations.Nullable;

/** Explicit recursive API; the historical DELETE endpoint remains empty-folder-only. */
@Path("/folders/{id}/deletion")
@Produces("application/json")
@Tag(name = "Folders")
@SecurityRequirement(name = "api_key")
public final class RecursiveFolderResource extends AbstractResourceServerResource {
  public RecursiveFolderResource(CedarConfig config) { super(config); }

  @GET
  @Operation(summary = "Inventory and check a recursive folder deletion")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Complete deletion inventory and blockers",
          content = @Content(schema = @Schema(implementation = Plan.class))),
      @ApiResponse(responseCode = "400", description = HOME_OR_SYSTEM_FOLDER,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", description = UNAUTHORIZED,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "403", description = NOT_THE_OWNER,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "404", description = NO_SUCH_FOLDER,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "406", description = NOT_ACCEPTABLE,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "409", description = "The complete inventory could not be checked, "
          + INVENTORY_INCOMPLETE,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "429", description = RATE_LIMITED,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = INTERNAL_ERROR,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "503", description = UNAVAILABLE,
          content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response preview(@PathParam(PP_ID) String id) throws Exception {
    CedarRequestContext c = context(id);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);
    try {
      return Response.ok(service(c, id).plan()).header("Cache-Control", "no-store").build();
    } catch (IllegalStateException e) {
      return refused(CedarResponse.conflict(), Reason.INVENTORY_UNAVAILABLE);
    }
  }
  @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record Confirmation(String token) {}
  @POST
  @Consumes("application/json")
  @Operation(summary = "Delete exactly the confirmed eligible folder inventory")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Completed or stopped deletion with confirmed progress",
          content = @Content(schema = @Schema(implementation = Outcome.class))),
      @ApiResponse(responseCode = "400", description = "The body carries no token in the form an inventory issues "
          + "(invalidInput), or is not JSON holding only a token (malformedJsonRequestBody). " + HOME_OR_SYSTEM_FOLDER
          + ". Nothing was deleted.",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", description = UNAUTHORIZED,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "403", description = NOT_THE_OWNER + " Nothing was deleted.",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "404", description = NO_SUCH_FOLDER,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "406", description = NOT_ACCEPTABLE,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "409", description = "Nothing was deleted. If the folder changed after the "
          + "confirmed inventory, or a blocker stops its deletion (folderCanNotBeDeleted), the body's objects.outcome "
          + "holds the outcome, with the status changed or blocked, the counts and the reason. If the inventory the "
          + "confirmation repeats before deleting could not be completed, " + INVENTORY_INCOMPLETE + ", the body "
          + "carries no outcome.",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "415", description = "The body is not declared as JSON",
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "429", description = RATE_LIMITED,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "500", description = INTERNAL_ERROR,
          content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "503", description = UNAVAILABLE,
          content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response delete(@PathParam(PP_ID) String id, Confirmation confirmation) throws Exception {
    CedarRequestContext c = context(id);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);
    c.request().getRequestBody().mustHaveOnly("token");
    if (confirmation == null || confirmation.token() == null || !confirmation.token().matches("[a-f0-9]{64}"))
      return refused(CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_INPUT), Reason.INVALID_TOKEN);
    Outcome outcome;
    try {
      outcome = service(c, id).execute(confirmation.token());
    } catch (IllegalStateException e) {
      // The confirmation repeats the inventory before it deletes anything, and only that repeat fails this way.
      return refused(CedarResponse.conflict(), Reason.INVENTORY_UNAVAILABLE);
    }
    return switch (outcome.status()) {
      case "changed", "blocked" -> refused(outcome);
      default -> Response.ok(outcome).header("Cache-Control", "no-store").build();
    };
  }
  private static final String HOME_OR_SYSTEM_FOLDER = "A home or system folder can never be deleted "
      + "(folderCanNotBeDeleted, with the reason userHomeFolder or systemFolder)";
  private static final String NOT_THE_OWNER = "Only the folder's owner may delete it and its contents, whatever "
      + "role another user holds (folderCanNotBeDeleted). A caller who cannot read the folder, or who lacks the "
      + "permission to delete folders, is also refused.";
  private static final String UNAUTHORIZED = "The request carries no valid credentials";
  private static final String INVENTORY_INCOMPLETE = "because the folder changed while it was read or a revision "
      + "or template reference could not be read";
  private static final String NO_SUCH_FOLDER = "The folder does not exist";
  private static final String NOT_ACCEPTABLE = "The request does not accept a JSON response";
  private static final String RATE_LIMITED = "The deployment limits each user's request rate, and the caller "
      + "exceeded it";
  private static final String INTERNAL_ERROR = "Internal server error";
  private static final String UNAVAILABLE = "The graph database, the artifact server or another service the "
      + "request depends on is unavailable";
  private CedarRequestContext context(String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.FOLDER_DELETE);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);
    userMustHaveCapabilityOnFolder(c, CedarFolderId.build(id), ResourceCapability.READ_RESOURCE);
    FolderServerFolder root = dataServices.getFolderServiceSession(c).findFolderById(CedarFolderId.build(id));
    if (root.isRoot() || root.isSystem() || root.isUserHome())
      throw new WebApplicationException(refused(CedarResponse.badRequest()
          .errorKey(CedarErrorKey.FOLDER_CAN_NOT_BE_DELETED)
          .errorReasonKey(root.isUserHome() ? CedarErrorReasonKey.USER_HOME_FOLDER
              : CedarErrorReasonKey.SYSTEM_FOLDER), Reason.PROTECTED_ROOT));
    requireOwner(dataServices.getResourcePermissionServiceSession(c), id);
    return c;
  }
  /**
   * A refusal in the shared error body, with the reason's message. Its error key names the kind of
   * refusal. The reason's protocol code is reported only by an outcome.
   */
  private static Response refused(CedarResponse.CedarResponseBuilder refusal, Reason reason) {
    return refusal.message(reason.message()).header("Cache-Control", "no-store").build();
  }
  /**
   * A refused confirmation reports its outcome in the shared error body, as a validation refusal
   * reports its findings.
   */
  private static Response refused(Outcome outcome) {
    CedarResponse.CedarResponseBuilder conflict = CedarResponse.conflict().object("outcome", outcome);
    if (outcome.status().equals("blocked")) conflict.errorKey(CedarErrorKey.FOLDER_CAN_NOT_BE_DELETED);
    return conflict.message(outcome.message()).header("Cache-Control", "no-store").build();
  }
  private static void requireOwner(ResourcePermissionServiceSession permissions, String root) {
    if (!permissions.userIsOwnerOfResource(CedarFolderId.build(root)))
      throw new WebApplicationException(refused(CedarResponse.forbidden()
          .errorKey(CedarErrorKey.FOLDER_CAN_NOT_BE_DELETED), Reason.NOT_OWNER));
  }
  private RecursiveFolderDeletion service(CedarRequestContext c, String root) {
    FolderServiceSession folders = dataServices.getFolderServiceSession(c);
    ResourcePermissionServiceSession permissions = dataServices.getResourcePermissionServiceSession(c);
    return new RecursiveFolderDeletion(new RecursiveFolderDeletion.Store() {
      private List<FileSystemResource> nodes() {
        return folders.findAllDescendantNodesById(CedarFolderId.build(root));
      }
      private Entry entry(FileSystemResource node, boolean content) throws Exception {
        var id = node.getResourceId();
        var path = folders.findNodePathExtract(node);
        int index = -1;
        for (int i = 0; i < path.size(); i++) if (path.get(i).getId().equals(node.getId())) index = i;
        if (index < 0) throw new IllegalStateException("The folder path changed while it was being checked");
        String parent = index == 0 ? "" : path.get(index - 1).getId();
        long revision;
        String etag = "";
        boolean protectedFolder = false;
        if (node instanceof FolderServerFolder folder) {
          var snapshot = folders.findVersionedFolderById(id.asFolderId());
          if (snapshot == null) throw new IllegalStateException("A folder disappeared during inventory");
          revision = snapshot.revision();
          etag = RevisionPreconditionParser.format(revision);
          protectedFolder = folder.isRoot() || folder.isUserHome() || folder.isSystem();
        } else {
          var snapshot = folders.findVersionedArtifactById(id.asArtifactId());
          if (snapshot == null) throw new IllegalStateException("An artifact disappeared during inventory");
          revision = snapshot.revision();
          if (content) {
            String url = cedarConfig.getMicroserviceUrlUtil().getArtifact().getArtifactTypeWithId(node.getType(), id.asArtifactId());
            try (var response = new ArtifactServiceClient(cedarConfig).get(url, c)) {
              EntityUtils.consume(response.getEntity());
              if (response.getCode() != 200 || response.getFirstHeader("ETag") == null)
                throw new IllegalStateException("Artifact revisions could not be fully checked");
              etag = response.getFirstHeader("ETag").getValue();
            }
          }
        }
        boolean readable = permissions.userHasCapability(id, ResourceCapability.READ_RESOURCE);
        // A type with no delete permission here is never deletable. The plan then refuses it as an
        // unknown type, before anything is deleted, rather than failing the request.
        CedarPermission deletePermission = deletePermission(node.getType());
        boolean deletable = deletePermission != null
            && permissions.userHasCapability(id, ResourceCapability.DELETE_RESOURCE)
            && c.requireCedarUser().has(deletePermission)
            && (node.getType() != CedarResourceType.VALUE_CONSTRAINT
                || cedarConfig.getValueConstraintFeatures().isDefinitionWrites());
        String previousVersion = node instanceof FolderServerSchemaArtifact version && version.getPreviousVersion() != null
            ? version.getPreviousVersion().getId() : null;
        return new Entry(node.getId(), node.getName(), node.getType().getValue(), parent, index,
            revision, etag, readable, deletable, protectedFolder, previousVersion);
      }
      @Override public Inventory inventory() throws Exception {
        requireOwner(permissions, root);
        List<Entry> entries = new ArrayList<>();
        for (FileSystemResource node : nodes()) entries.add(entry(node, true));
        Map<String, List<String>> references = new TreeMap<>();
        collectReferences(entries.stream().filter(e -> e.type().equals("template")).map(Entry::id).toList(),
            "templates", references);
        collectReferences(entries.stream().filter(e -> RecursiveFolderDeletion.VALUE_CONSTRAINT.equals(e.type()) && e.deletable())
            .map(Entry::id).toList(), "value-constraints", references);
        // Detect changes during the scan too, rather than presenting a mix of two different trees.
        Map<String, Entry> checked = new HashMap<>();
        for (FileSystemResource node : nodes()) checked.put(node.getId(), entry(node, false));
        if (checked.size() != entries.size() || entries.stream().anyMatch(e -> !sameGraph(e, checked.get(e.id()))))
          throw new IllegalStateException("The folder changed during inventory. Please try again.");
        requireOwner(permissions, root);
        return new Inventory(entries, references);
      }
      @Override public Map<String, OutsideInstance> readableOutsideInstances(Set<String> ids) {
        return resolveReadableOutsideInstances(folders, permissions, ids);
      }
      // An omitted target must never be mistaken for an empty list of referrers. Only add the
      // exact keys requested in this batch, so one service cannot certify a different type.
      private void collectReferences(List<String> targets, String collection, Map<String, List<String>> references) {
        if (targets.isEmpty()) return;
        String url = cedarConfig.getServers().getArtifact().getBase().replaceAll("/$", "")
            + "/" + collection + "/deletion-references";
        for (int offset = 0; offset < targets.size(); offset += 1000) {
          List<String> batch = targets.subList(offset, Math.min(offset + 1000, targets.size()));
          try {
            String request = JsonMapper.STRICT_MAPPER.writeValueAsString(
                batch.stream().map(linkedDataUtil::resourceRequestId).toList());
            try (var response = new ArtifactServiceClient(cedarConfig).post(url, c, request,
                org.metadatacenter.util.http.HttpTimeouts.BATCH)) {
              if (response.getCode() != 200 || response.getEntity() == null)
                throw new IllegalStateException("Reference check failed");
              var results = JsonMapper.STRICT_MAPPER.readTree(EntityUtils.toString(response.getEntity()));
              if (results == null || !results.isObject() || results.size() != batch.size())
                throw new IllegalStateException("Incomplete reference inventory");
              for (String target : batch) {
                var ids = results.path(target);
                if (!ids.isArray()) throw new IllegalStateException("Missing reference inventory");
                List<String> referrers = new ArrayList<>();
                for (var id : ids) {
                  if (!id.isTextual() || id.textValue().isBlank())
                    throw new IllegalStateException("Invalid reference inventory");
                  referrers.add(id.textValue());
                }
                references.put(target, referrers);
              }
            }
          } catch (Exception e) {
            throw new IllegalStateException("Artifact references could not be fully checked", e);
          }
        }
      }
      @Override public Reservation reserveConstraints(List<String> ids) {
        UUID operation = UUID.randomUUID();
        Reservation release = () -> {
          try {
            reservation(operation, List.of(), true);
          } catch (Exception e) {
            // Cleanup failure must not disguise the outcome of a completed or partial deletion.
            org.slf4j.LoggerFactory.getLogger(RecursiveFolderResource.class)
                .warn("Deletion reservations could not be released and will expire", e);
          }
        };
        try {
          for (int offset = 0; offset < ids.size(); offset += 1000) {
            reservation(operation, ids.subList(offset, Math.min(offset + 1000, ids.size())), false);
          }
          return release;
        } catch (Exception e) {
          release.close();
          throw new IllegalStateException("Unable to reserve all value constraints", e);
        }
      }

      private void reservation(UUID operation, List<String> ids, boolean release) throws Exception {
        String url = cedarConfig.getServers().getArtifact().getBase().replaceAll("/$", "")
            + "/value-constraints/deletion-reservations";
        String body = JsonMapper.STRICT_MAPPER.writeValueAsString(
            Map.of("operation", operation.toString(), "ids", ids, "release", release));
        try (var response = new ArtifactServiceClient(cedarConfig).post(url, c, body,
            org.metadatacenter.util.http.HttpTimeouts.BATCH)) {
          EntityUtils.consume(response.getEntity());
          if (response.getCode() != 204) throw new IllegalStateException("Deletion reservation refused");
        }
      }

      @Override public Step delete(Entry expected) throws Exception {
        // A transfer must revoke the former owner's recursive operation, even if editor access remains.
        if (!permissions.userIsOwnerOfResource(CedarFolderId.build(root)))
          return new Step(false, Reason.NOT_OWNER);
        CedarResourceType expectedType = CedarResourceType.forValue(expected.type());
        if (expectedType == null) {
          throw new IllegalStateException("The entry " + expected.id() + " has the unknown type " + expected.type());
        }
        if (expectedType == CedarResourceType.VALUE_CONSTRAINT
            && !cedarConfig.getValueConstraintFeatures().isDefinitionWrites())
          return new Step(false, Reason.ARTIFACT_REFUSED);
        var id = filesystemResourceId(expected.id(), expectedType);
        var node = folders.findResourceById(id);
        if (node == null || folders.findNodePathExtract(node).stream().noneMatch(p -> p.getId().equals(root))
            || !sameGraph(expected, entry(node, false)))
          return new Step(false, Reason.ITEM_CHANGED);
        if (node instanceof FolderServerFolder folder) {
          if (folder.isSystem() || folder.isRoot() || folder.isUserHome() ||
              !folders.deleteFolderById(id.asFolderId(), RevisionPreconditionParser.parse(expected.etag()),
                  folderChangedEvent(id.asFolderId())))
            return new Step(false, Reason.FOLDER_CHANGED);
          removeFolderFromIndexNow(id);
          return new Step(true, Reason.COMPLETED);
        }
        try (Response response = executeArtifactDelete(c, node.getType(), id.asArtifactId(), expected.etag())) {
          return response.getStatus() == 204 ? new Step(true, Reason.COMPLETED) : new Step(false,
              response.getStatus() == 202 ? Reason.CLEANUP_PENDING : Reason.ARTIFACT_REFUSED);
        }
      }
    }, c.requireCedarUser().getId(), root);
  }
  static Map<String, OutsideInstance> resolveReadableOutsideInstances(
      FolderServiceSession folders,
      ResourcePermissionServiceSession permissions,
      Collection<String> ids) {
    Map<String, OutsideInstance> readable = new HashMap<>();
    for (String refId : ids) {
      if (refId == null || refId.isBlank()) continue;
      CedarTemplateInstanceId instanceId;
      try {
        instanceId = CedarTemplateInstanceId.build(refId);
      } catch (IllegalArgumentException e) {
        continue;
      }
      if (instanceId == null || !permissions.userHasCapability(instanceId, ResourceCapability.READ_RESOURCE)) {
        continue;
      }
      FolderServerArtifact node = folders.findArtifactById(instanceId);
      if (node == null) continue;
      String parentId = null;
      String parentName = null;
      var path = folders.findNodePathExtract(node);
      if (path != null) {
        int index = -1;
        for (int i = 0; i < path.size(); i++) {
          if (node.getId().equals(path.get(i).getId())) {
            index = i;
            break;
          }
        }
        if (index > 0) {
          var parent = path.get(index - 1);
          if (parent.getId() != null && !parent.getId().isBlank()) {
            CedarFolderId parentFolderId = CedarFolderId.build(parent.getId());
            if (parentFolderId != null
                && permissions.userHasCapability(parentFolderId, ResourceCapability.READ_RESOURCE)) {
              parentId = parent.getId();
              parentName = parent.getName() == null ? "" : parent.getName();
            }
          }
        }
      }
      readable.put(refId, new OutsideInstance(
          node.getId(),
          node.getName() == null ? "" : node.getName(),
          parentId,
          parentName));
    }
    return readable;
  }
  private static boolean sameGraph(Entry a, @Nullable Entry b) {
    return b != null && a.id().equals(b.id()) && a.type().equals(b.type()) && a.parentId().equals(b.parentId())
        && a.graphRevision() == b.graphRevision() && a.readable() == b.readable() && a.deletable() == b.deletable()
        && a.protectedFolder() == b.protectedFolder();
  }
  /** The permission that deleting a resource of a type requires, or null for a type this operation does not know. */
  private static @Nullable CedarPermission deletePermission(CedarResourceType type) {
    return switch (type) {
      case FOLDER -> CedarPermission.FOLDER_DELETE;
      case TEMPLATE -> CedarPermission.TEMPLATE_DELETE;
      case ELEMENT -> CedarPermission.TEMPLATE_ELEMENT_DELETE;
      case FIELD -> CedarPermission.TEMPLATE_FIELD_DELETE;
      case INSTANCE -> CedarPermission.TEMPLATE_INSTANCE_DELETE;
      case VALUE_CONSTRAINT -> CedarPermission.VALUE_CONSTRAINT_DELETE;
      default -> null;
    };
  }
}
