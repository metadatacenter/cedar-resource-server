package org.metadatacenter.cedar.resource.resources;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.NameLength;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.bridge.GraphDbPermissionReader;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerFolderCurrentUserReport;
import org.metadatacenter.operation.CedarOperations;
import org.metadatacenter.rest.assertion.noun.CedarParameter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.cache.user.ProvenanceNameUtil;
import org.metadatacenter.server.security.model.auth.CedarNodePermissionsWithExtract;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.CedarUrlUtil;
import org.metadatacenter.util.http.RevisionPreconditionParser;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.UriBuilder;
import java.net.URI;

import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.model.ModelNodeNames.SCHEMA_ORG_DESCRIPTION;
import static org.metadatacenter.model.ModelNodeNames.SCHEMA_ORG_NAME;
import static org.metadatacenter.rest.assertion.GenericAssertions.*;
import org.jspecify.annotations.Nullable;

@Path("/folders")
@Tag(name = "Folders")
@SecurityRequirement(name = "api_key")
public class FoldersResource extends AbstractResourceServerResource {

  public FoldersResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @POST
  @Timed
  @Operation(summary = "Create a folder", description = "Create a folder.")
  @RequestBody(description = "The folder to be created", required = true,
      content = @Content(schema = @Schema(ref = "#/components/schemas/FolderCreateRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "201", description = "A folder",
          content = @Content(schema = @Schema(ref = "#/components/schemas/Folder")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response createFolder() throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.request().getRequestBody().mustHaveOnly("folderId", "path", SCHEMA_ORG_NAME, SCHEMA_ORG_DESCRIPTION);
    CedarFolderId newFolderId = linkedDataUtil.buildNewLinkedDataIdObject(CedarFolderId.class);
    return createFolderWithId(c, newFolderId);
  }

  @GET
  @Timed
  @Path("/{id}")
  @Operation(summary = "Get a folder", description = "Get a folder.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A folder and what the current user may do with it",
          content = @Content(schema = @Schema(ref = "#/components/schemas/FolderDetails")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findFolder(
      @Parameter(description = "Folder identifier. Example: https://repo.metadatacenter.org/folders/"
          + "8bc64ab5-df6b-48c8-8c61-6c016245918e", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);

    c.must(c.user()).have(CedarPermission.FOLDER_READ);
    CedarFolderId fid = CedarFolderId.build(id);

    userMustHaveCapabilityOnFolder(c, fid, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.READ_RESOURCE);
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    VersionedResource<FolderServerFolder> snapshot = folderSession.findVersionedFolderById(fid);
    if (snapshot == null) {
      return CedarResponse.notFound().id(id).errorKey(CedarErrorKey.FOLDER_NOT_FOUND)
          .message("The folder can not be found by id").build();
    }
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);
    FolderServerFolderCurrentUserReport folderServerFolder = GraphDbPermissionReader.getFolderCurrentUserReport(
        c, folderSession, permissionSession, snapshot.resource());
    ProvenanceNameUtil.addProvenanceDisplayName(folderServerFolder);
    return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(snapshot.revision()))
        .entity(folderServerFolder).build();
  }

  @GET
  @Timed
  @Path("/{id}/details")
  @Operation(summary = "Get the details of a folder", description = "Get the details of a folder.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A folder and what the current user may do with it",
          content = @Content(schema = @Schema(ref = "#/components/schemas/FolderDetails")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findFolderDetails(
      @Parameter(description = "Folder identifier. Example: https://repo.metadatacenter.org/folders/"
          + "8bc64ab5-df6b-48c8-8c61-6c016245918e", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    return findFolder(id);
  }

  @PUT
  @Timed
  @Path("/{id}")
  @Operation(summary = "Replace a folder", description = "Replace the name and description, or create a folder under the supplied "
      + "identifier. An existing folder is updated only with the ETag returned by GET in If-Match. Without "
      + "If-Match the request can only create, so on an existing folder it answers 428 whatever its body, and "
      + "a create repeated after its answer was lost cannot make a second folder.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatchForCreateOrReplace"))
  @RequestBody(description = "The new name and description of the folder, or the folder to create under the supplied identifier.",
      required = true, content = @Content(schema = @Schema(ref = "#/components/schemas/FolderReplaceRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A folder",
          content = @Content(schema = @Schema(ref = "#/components/schemas/Folder")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "201", description = "A folder created with the supplied identifier",
          content = @Content(schema = @Schema(ref = "#/components/schemas/Folder")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response createOrUpdateFolder(
      @Parameter(description = "Folder identifier. Example: https://repo.metadatacenter.org/folders/"
          + "8bc64ab5-df6b-48c8-8c61-6c016245918e", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);

    c.must(id).be(ValidId);
    c.must(c.user()).have(CedarPermission.FOLDER_UPDATE);
    c.must(c.request().getRequestBody()).be(NonEmpty);
    CedarFolderId folderId = CedarFolderId.build(id);

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    FolderServerFolder folder = folderSession.findFolderById(folderId);
    if (folder != null) {
      // Without If-Match this PUT cannot be an update, so a body shaped for creating the folder is a
      // create of an identifier already in use. The answer says so, as the artifact routes do, rather than
      // calling the body malformed: a caller retrying a create it is unsure of then reads 428 as "this
      // identifier is taken, look again" without parsing a message.
      if (RevisionPreconditionParser.isAbsent(c.getIfMatchHeader())) {
        return CedarResponse.preconditionRequired()
            .id(folderId)
            .message("The folder already exists; updating it requires the ETag returned by GET in If-Match")
            .build();
      }
      userMustHaveCapabilityOnFolder(c, folderId,
          org.metadatacenter.server.security.model.permission.resource.ResourceCapability.UPDATE_RESOURCE);
      Response invalid = validateFolderReplacement(c, id);
      if (invalid != null) return invalid;
      // validateFolderReplacement refused a request without a body.
      JsonNode body = c.request().getRequestBody().requireJson();
      if (body.has("folderId") || body.has("path")) {
        folderSession.addPathAndParentId(folder);
        String parentId = body.has("folderId")
            ? linkedDataUtil.resolveResourceId(CedarResourceType.FOLDER, body.get("folderId").asText()) : null;
        FolderServerFolder parent = body.has("path") ? folderSession.findFolderByPath(body.get("path").asText()) : null;
        if (body.has("path")) parentId = parent == null ? null : parent.getId();
        FolderServerFolder currentParent = folderSession.findFolderByPath(folder.getParentPath());
        if (currentParent == null || !java.util.Objects.equals(currentParent.getId(), parentId)) {
          return CedarResponse.badRequest().message("PUT cannot move a folder; use the move command").build();
        }
      }
      return updateFolderNameAndDescriptionInGraphDb(c, folderId,
          c.request().getRequestBody().get(SCHEMA_ORG_NAME), c.request().getRequestBody().get(SCHEMA_ORG_DESCRIPTION), true);
    } else {
      if (c.getIfMatchHeader() != null && !c.getIfMatchHeader().isBlank()) {
        return CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.PRECONDITION_FAILED)
            .id(folderId)
            .message("The folder no longer exists")
            .build();
      }
      Response invalid = validateFolderReplacement(c, id);
      if (invalid != null) return invalid;
      return createFolderWithId(c, folderId);
    }
  }

  private @Nullable Response validateFolderReplacement(CedarRequestContext c, String id) throws CedarException {
    JsonNode body = c.request().getRequestBody()
        .mustHaveOnly(LinkedData.ID, "folderId", "path", SCHEMA_ORG_NAME, SCHEMA_ORG_DESCRIPTION).asJson();
    if (body == null || !body.isObject() || !body.path(SCHEMA_ORG_NAME).isTextual()
        || body.path(SCHEMA_ORG_NAME).asText().isBlank() || !body.path(SCHEMA_ORG_DESCRIPTION).isTextual()) {
      return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_INPUT)
          .message("PUT requires schema:name (a nonempty string) and schema:description (a string); use PATCH for partial changes")
          .build();
    }
    for (String key : java.util.List.of("folderId", "path", LinkedData.ID)) {
      if (body.has(key) && (!body.get(key).isTextual() || body.get(key).asText().isBlank())) {
        return CedarResponse.badRequest().message(key + " must be a nonempty string").build();
      }
    }
    if (body.has("folderId") && body.has("path")) {
      return CedarResponse.badRequest().errorKey(CedarErrorKey.PARENT_FOLDER_SPECIFIED_TWICE)
          .message("Supply folderId or path, not both").build();
    }
    if (body.has(LinkedData.ID) && !id.equals(body.get(LinkedData.ID).asText())) {
      return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA)
          .message("The folder @id must match the identifier in the path").build();
    }
    return null;
  }

  @PATCH
  @Timed
  @Path("/{id}")
  @Consumes(org.metadatacenter.constant.HttpConstants.CONTENT_TYPE_APPLICATION_MERGE_PATCH_JSON)
  @Produces(jakarta.ws.rs.core.MediaType.APPLICATION_JSON)
  @Operation(summary = "Change the name, description or open state of a folder", description = "Set schema:name and/or schema:description, or expose the folder through OpenView, or "
      + "withdraw it, with {\"isOpen\": true} or {\"isOpen\": false}. Use the ETag returned by GET /folders/{id}.",
      tags = {"Folders", "OpenView"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "The new name and/or description, or the OpenView state", required = true,
      content = @Content(schema = @Schema(ref = "#/components/schemas/ResourceStatePatch")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The folder, with its new OpenView state",
          content = @Content(schema = @Schema(ref = "#/components/schemas/Folder")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The body is not {\"isOpen\": true} or {\"isOpen\": false}"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response patchFolder(
      @Parameter(description = "Folder identifier.", required = true) @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    if (c.request().getRequestBody().asJson() == null
        || !c.request().getRequestBody().asJson().has("isOpen")) {
      return renameResource(CedarResourceType.FOLDER, id, c);
    }
    return patchFolderOpenState(id, c);
  }

  @DELETE
  @Timed
  @Path("/{id}")
  @Operation(summary = "Delete a folder", description = "Delete a folder.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @ApiResponses({
      @ApiResponse(responseCode = "204", description = "Successful operation (no content)"),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response deleteFolder(
      @Parameter(description = "Folder identifier. Example: https://repo.metadatacenter.org/folders/"
          + "8bc64ab5-df6b-48c8-8c61-6c016245918e", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);

    c.must(c.user()).have(CedarPermission.FOLDER_DELETE);
    CedarFolderId fid = CedarFolderId.build(id);
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);

    // A home or system folder can never be deleted, so nobody holds the capability to delete one.
    // Someone who can see the folder is told why, as a rename or a recursive deletion of it tells
    // them. Anyone else is refused below as for any folder they cannot delete, and learns nothing
    // about it.
    if (dataServices.getResourcePermissionServiceSession(c).userHasCapability(fid,
        org.metadatacenter.server.security.model.permission.resource.ResourceCapability.READ_RESOURCE)) {
      FolderServerFolder seen = folderSession.findFolderById(fid);
      if (seen != null && (seen.isUserHome() || seen.isSystem())) {
        return CedarResponse.badRequest()
            .id(id)
            .errorKey(CedarErrorKey.FOLDER_CAN_NOT_BE_DELETED)
            .errorReasonKey(seen.isUserHome() ? CedarErrorReasonKey.USER_HOME_FOLDER : CedarErrorReasonKey.SYSTEM_FOLDER)
            .message(seen.isUserHome() ? "User home folders can not be deleted" : "System folders can not be deleted")
            .build();
      }
    }

    userMustHaveCapabilityOnFolder(c, fid, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.DELETE_RESOURCE);

    FolderServerFolder folder = folderSession.findFolderById(fid);

    if (folder == null) {
      return CedarResponse.notFound()
          .id(id)
          .errorKey(CedarErrorKey.FOLDER_NOT_FOUND)
          .message("The folder can not be found by id")
          .build();
    } else {
      long contentCount = folderSession.findFolderContentsUnfilteredCount(fid);
      if (contentCount > 0) {
        return CedarResponse.badRequest()
            .id(id)
            .errorKey(CedarErrorKey.FOLDER_CAN_NOT_BE_DELETED)
            .errorReasonKey(CedarErrorReasonKey.NON_EMPTY_FOLDER)
            .message("Non-empty folders can not be deleted")
            .build();
      } else {
        String ifMatch = c.getIfMatchHeader();
        if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
          return CedarResponse.preconditionRequired()
              .message("Deleting a folder requires the ETag returned by GET in If-Match")
              .build();
        }
        boolean deleted;
        try {
          deleted = folderSession.deleteFolderById(fid, RevisionPreconditionParser.parse(ifMatch), folderChangedEvent(fid));
        } catch (RevisionConflictException e) {
          return CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.PRECONDITION_FAILED)
              .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
              .message("The folder has been updated since it was read")
              .build();
        }
        if (deleted) {
          removeFolderFromIndexNow(fid);
          return CedarResponse.noContent().build();
        }
        if (folderSession.findFolderById(fid) == null) {
          return CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.PRECONDITION_FAILED)
              .message("The folder was deleted before this deletion could be applied")
              .build();
        }
        return CedarResponse.badRequest()
            .id(id)
            .errorKey(CedarErrorKey.FOLDER_CAN_NOT_BE_DELETED)
            .errorReasonKey(CedarErrorReasonKey.NON_EMPTY_FOLDER)
            .message("The folder became non-empty before it could be deleted")
            .build();
      }
    }
  }

  @GET
  @Timed
  @Path("/{id}/permissions")
  @Operation(summary = "Get permissions of a folder", description = "Get permissions of a folder.", tags = {"Folders", "Permissions"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The folder's permissions",
          content = @Content(schema = @Schema(implementation = CedarNodePermissionsWithExtract.class)),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getFolderPermissions(
      @Parameter(description = "Folder identifier. Example: https://repo.metadatacenter.org/folders/"
          + "8bc64ab5-df6b-48c8-8c61-6c016245918e", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);

    c.must(c.user()).have(CedarPermission.FOLDER_READ);
    CedarFolderId fid = CedarFolderId.build(id);

    return generateResourcePermissionsResponse(c, fid);
  }

  @PUT
  @Timed
  @Path("/{id}/permissions")
  @Operation(summary = "Update permissions of a folder", description = "Update permissions of a folder.", tags = {"Folders", "Permissions"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "Complete replacement for the folder's direct grants.", required = true,
      content = @Content(schema = @Schema(ref = "#/components/schemas/ResourceAclUpdateRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The folder's updated permissions",
          content = @Content(schema = @Schema(implementation = CedarNodePermissionsWithExtract.class)),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response updateFolderPermissions(
      @Parameter(description = "Folder identifier. Example: https://repo.metadatacenter.org/folders/"
          + "8bc64ab5-df6b-48c8-8c61-6c016245918e", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);

    c.must(c.user()).have(CedarPermission.FOLDER_UPDATE);
    CedarFolderId fid = CedarFolderId.build(id);

    return updateResourcePermissions(c, fid);
  }


  private Response createFolderWithId(CedarRequestContext c, CedarFolderId newFolderId) throws CedarException {
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.FOLDER_CREATE);
    c.must(c.request().getRequestBody()).be(NonEmpty);

    CedarParameter folderIdP = c.request().getRequestBody().get("folderId");
    CedarParameter path = c.request().getRequestBody().get("path");

    if (folderIdP.isEmpty() && path.isEmpty()) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.PARENT_FOLDER_NOT_SPECIFIED)
          .message("You need to supply either path or folderId parameter identifying the parent folder")
          .build();
    }

    if (!folderIdP.isEmpty() && !path.isEmpty()) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.PARENT_FOLDER_SPECIFIED_TWICE)
          .message("You need to supply either path or folderId parameter (not both) identifying the parent folder")
          .build();
    }

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    FolderServerFolder parentFolder = null;

    String pathV = null;
    String folderIdV = null;

    String normalizedPath = null;
    if (!path.isEmpty()) {
      pathV = path.stringValue();
      normalizedPath = folderSession.normalizePath(pathV);
      if (!normalizedPath.equals(pathV)) {
        return CedarResponse.badRequest()
            .errorKey(CedarErrorKey.PATH_NOT_NORMALIZED)
            .message("You must supply the path of the new folder in normalized form!")
            .build();
      }
      parentFolder = folderSession.findFolderByPath(pathV);
    }

    if (!folderIdP.isEmpty()) {
      folderIdV = linkedDataUtil.resolveResourceId(CedarResourceType.FOLDER, folderIdP.stringValue());
      CedarFolderId fidv = CedarFolderId.build(folderIdV);
      userMustHaveCapabilityOnFolder(c, fidv, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.CREATE_IN_FOLDER);
      parentFolder = folderSession.findFolderById(fidv);
    }

    if (parentFolder == null) {
      return CedarResponse.badRequest()
          .parameter("path", path)
          .parameter("folderId", folderIdV)
          .errorKey(CedarErrorKey.PARENT_FOLDER_NOT_FOUND)
          .message("The parent folder is not present!")
          .build();
    }

    // A path identifies the same parent as folderId and must carry the same authorization check.
    if (folderIdP.isEmpty()) {
      userMustHaveCapabilityOnFolder(c, parentFolder.getResourceId(), org.metadatacenter.server.security.model.permission.resource.ResourceCapability.CREATE_IN_FOLDER);
    }


    // get name parameter
    CedarParameter name = c.request().getRequestBody().get(SCHEMA_ORG_NAME);
    name.trim();
    c.must(name).be(NonEmpty);

    String nameV = presentValue(name);
    NameLength.check(nameV);
    // test new folder name syntax
    String normalizedName = folderSession.sanitizeName(nameV);
    if (!normalizedName.equals(nameV)) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.CREATE_INVALID_FOLDER_NAME)
          .message("The new folder name contains invalid characters!")
          .parameter(SCHEMA_ORG_NAME, name.stringValue())
          .build();
    }

    CedarParameter description = c.request().getRequestBody().get(SCHEMA_ORG_DESCRIPTION);
    description.trim();
    c.must(description).be(NonNull);

    // check for an existing resource with the same name in the parent folder
    FolderServerFolder newFolder = null;
    FileSystemResource newFolderCandidate = folderSession.findFilesystemResourceByParentFolderIdAndName(parentFolder.getResourceId(), nameV);
    if (newFolderCandidate != null) {
      return CedarResponse.conflict()
          .parameter("parentFolderId", parentFolder.getId())
          .parameter("name", name)
          .errorKey(CedarErrorKey.NODE_ALREADY_PRESENT)
          .message("There is already a resource with the same name at the requested location!")
          .parameter("conflictingResourceType", newFolderCandidate.getType().getValue())
          .parameter("conflictingResourceId", newFolderCandidate.getId())
          .build();
    }

    String descriptionV = description.stringValue();

    FolderServerFolder brandNewFolder = new FolderServerFolder();
    brandNewFolder.setName(nameV);
    brandNewFolder.setDescription(descriptionV);
    try {
      newFolder = folderSession.createFolderAsChildOfId(brandNewFolder, parentFolder.getResourceId(), newFolderId,
          folderChangedEvent(newFolderId));
    } catch (org.metadatacenter.server.SiblingNameConflictException e) {
      return siblingNameConflictResponse(nameV);
    }

    if (newFolder == null) {
      return CedarResponse.badRequest()
          .parameter("path", pathV)
          .parameter("parentFolderId", parentFolder.getId())
          .parameter("name", nameV)
          .errorKey(CedarErrorKey.FOLDER_NOT_CREATED)
          .message("The folder was not created!")
          .build();
    }

    UriBuilder builder = uriInfo.getBaseUriBuilder().path("folders");
    URI uri = builder.path(CedarUrlUtil.urlEncode(linkedDataUtil.resourcePathId(CedarResourceType.FOLDER, newFolder.getId()))).build();
    indexFolderNow(newFolder, c);
    return Response.created(uri).header(HttpHeaders.ETAG, RevisionPreconditionParser.format(1L))
        .entity(newFolder).build();
  }
  @PATCH
  @Timed
  @Path("/{id}/permissions")
  @Consumes(jakarta.ws.rs.core.MediaType.APPLICATION_JSON)
  @Operation(summary = "Transfer ownership", description = "Change the owner using the permissions ETag in If-Match.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.TransferOwnershipRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Updated permissions",
          content = @Content(schema = @Schema(implementation = CedarNodePermissionsWithExtract.class)),
          headers = @io.swagger.v3.oas.annotations.headers.Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", description = "Invalid owner or request body", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "403", description = "Forbidden", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "404", description = "Resource not found", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", description = "Internal server error", content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response transferOwnership(@PathParam(PP_ID) String id) throws CedarException {
    return transferResourceOwnership(CedarResourceType.FOLDER, id);
  }

}
