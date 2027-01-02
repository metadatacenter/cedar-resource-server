package org.metadatacenter.cedar.resource.resources;

import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.PATCH;
import com.codahale.metrics.annotation.Timed;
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
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.cedar.resource.deletion.RecursiveFolderDeletion;
import org.metadatacenter.cedar.resource.resources.swaggermodel.TemplateReferencesResponse;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.HttpTimeouts;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.artifact.SchemaArtifactDocument;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.security.model.auth.CedarNodePermissionsWithExtract;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.metadatacenter.constant.CedarQueryParameters.QP_COMPACT;
import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.CedarQueryParameters.QP_VERBATIM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_FOLDER_ID;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import static org.metadatacenter.util.http.TemplateUpdateQuery.ALLOW_BREAKING_UPDATE;

@Path("/templates")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Templates")
@SecurityRequirement(name = "api_key")
public class TemplatesResource extends AbstractResourceServerResource {

  public TemplatesResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @POST
  @Timed
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Consumes({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Operation(summary = "Create a template", description = "Create a template. The body can be JSON or YAML, selected via "
      + "the Content-Type header. A YAML body must be the full or minimal form: the compact form is "
      + "a lossy read-time convenience and is rejected.")
  @RequestBody(description = "The template to be created", required = true, content = @Content(schema = @Schema(implementation = SchemaArtifactDocument.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "201", description = "A template", content = @Content(schema = @Schema(implementation = SchemaArtifactDocument.class)),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response createTemplate(
      @Parameter(description = "Folder identifier. The artifact will be created in this folder. The user must have the "
          + "createInFolder capability on the folder. If not provided, the artifact will be created in the user's home folder.")
      @QueryParam(QP_FOLDER_ID) Optional<String> folderId,
      @Parameter(description = "Not supported on write operations; write responses always render the full form.")
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      @Parameter(hidden = true) String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.TEMPLATE_CREATE);
    rejectCompactOnWriteOperations(compactParam);
    String content = schemaRequestBody(requestBody, CedarResourceType.TEMPLATE);
    Response artifactResponse = executeResourceCreationOnArtifactServerAndGraphDb(c, CedarResourceType.TEMPLATE, Optional.empty(), folderId, content);
    return negotiateArtifactResponse(artifactResponse, CedarResourceType.TEMPLATE);
  }

  @GET
  @Timed
  @Path("/{id}")
  @Parameter(name = "format", in = io.swagger.v3.oas.annotations.enums.ParameterIn.QUERY,
      description = "Output representation; overrides Accept. Unknown or repeated values return 400. "
          + "RDF N-Quads is supported for instances only; schema artifacts return 406.",
      schema = @Schema(type = "string", allowableValues = {"jsonld", "json", "yaml", "rdf-nquad"}))
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Parameter(name = "If-None-Match", in = io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER,
      description = "A matching representation tag returns 304.", schema = @Schema(type = "string"))
  @Operation(summary = "Get a template", description = "Get a template as JSON or YAML, selected via the Accept header.")
  @ApiResponses({
      @ApiResponse(responseCode = "304", description = "The selected representation is unchanged",
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "200", description = "A template", content = @Content(schema = @Schema(implementation = SchemaArtifactDocument.class)),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The requested representation is not supported for this artifact"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findTemplate(
      @Parameter(description = "Template identifier. Example: https://repo.metadatacenter.org/templates/"
          + "8bc64ab5-df6b-48c8-8c61-6c016245918e", required = true)
      @PathParam(PP_ID) String id,
      @Parameter(description = "When requesting YAML, produce a compact representation.")
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.TEMPLATE, id);

    c.must(c.user()).have(CedarPermission.TEMPLATE_READ);
    CedarTemplateId tid = CedarTemplateId.build(id);

    userMustHaveCapabilityOnArtifact(c, tid, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.READ_RESOURCE);
    return conditionalRead(executeArtifactGetNegotiated(c, CedarResourceType.TEMPLATE, tid, compactParam));
  }

  @GET
  @Timed
  @Path("/{id}/download")
  @Parameter(name = "format", in = io.swagger.v3.oas.annotations.enums.ParameterIn.QUERY,
      description = "Output representation; overrides Accept. Unknown or repeated values return 400. "
          + "RDF N-Quads is supported for instances only; schema artifacts return 406.",
      schema = @Schema(type = "string", allowableValues = {"jsonld", "json", "yaml", "rdf-nquad"}))
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Operation(summary = "Download a template", description = "Download a template as JSON or YAML, selected via the Accept "
      + "header.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The template content as an attachment",
          content = @Content(schema = @Schema(implementation = SchemaArtifactDocument.class)),
          headers = @Header(name = "Content-Disposition", description = "The response is an attachment named after the template's identifier.",
              schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The requested representation is not supported for this artifact"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getTemplateDownload(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id,
      @Parameter(description = "When downloading YAML, produce a compact representation.")
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.TEMPLATE, id);

    c.must(c.user()).have(CedarPermission.TEMPLATE_READ);
    CedarTemplateId tid = CedarTemplateId.build(id);

    userMustHaveCapabilityOnArtifact(c, tid, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.READ_RESOURCE);

    return downloadArtifact(c, CedarResourceType.TEMPLATE, tid, compactParam);
  }

  @GET
  @Timed
  @Path("/{id}/details")
  @Operation(summary = "Get details of a template", description = "Get details of a template.", tags = {"Templates", "Resource Details"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The template's details",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactDetails")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findTemplateDetails(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.TEMPLATE, id);

    c.must(c.user()).have(CedarPermission.TEMPLATE_READ);
    CedarTemplateId tid = CedarTemplateId.build(id);

    return getDetails(c, tid);
  }

  @PUT
  @Timed
  @Path("/{id}")
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Consumes({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Operation(summary = "Update a template", description = "Update a template. The body can be JSON or YAML, selected via "
      + "the Content-Type header. A YAML body must be the full or minimal form: the compact form is "
      + "a lossy read-time convenience and is rejected. An update that changes the schema of a template with "
      + "instances is refused with 409, even when it only adds to the template. Publish the template and apply "
      + "the change to a new draft, or set allow_breaking_update. POST /template-update-checks/{id} reports the "
      + "impact without writing.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatchForCreateOrReplace"))
  @RequestBody(description = "The template to be updated", required = true, content = @Content(schema = @Schema(implementation = SchemaArtifactDocument.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A template",
          content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(ref = "#/components/schemas/ArtifactRecord")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "201", description = "A template created with the supplied identifier",
          content = @Content(schema = @Schema(implementation = SchemaArtifactDocument.class)),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The template has instances and the update changes the schema they are validated against "
              + "(templateReferencedInInstances). The parameters count the instances, readable and hidden, and "
              + "the changes. Nothing was written"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response updateTemplate(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id,
      @Parameter(description = "Folder identifier.") @QueryParam(QP_FOLDER_ID) Optional<String> folderId,
      @Parameter(description = "Not supported on write operations; write responses always render the full form.")
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      @Parameter(description = "Admin only. Replace the artifact with exactly the document supplied: no provenance stamped, no child identifier minted. The artifact must exist and the body must be JSON. A published artifact may be replaced this way, since a verbatim write states the whole document rather than editing it.")
      @QueryParam(QP_VERBATIM) Optional<Boolean> verbatimParam,
      @Parameter(description = "Save the update even though it changes the schema of a template that has instances. Stored instances can become invalid. It permits changes to existing fields and elements. Adding, removing or replacing a child of a template with instances is refused regardless.")
      @QueryParam(ALLOW_BREAKING_UPDATE) Optional<Boolean> allowBreakingUpdateParam,
      @Parameter(hidden = true) String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.TEMPLATE, id);
    CedarTemplateId tid = CedarTemplateId.build(id);

    rejectCompactOnWriteOperations(compactParam);
    boolean verbatim = verbatimParam != null && verbatimParam.isPresent() && verbatimParam.get();
    if (verbatim) {
      c.must(c.user()).have(CedarPermission.WRITE_ARTIFACT_VERBATIM);
    }
    rejectYamlVerbatimWrite(verbatim);
    String content = schemaRequestBody(requestBody, CedarResourceType.TEMPLATE);
    Response artifactResponse = executeResourceCreateOrUpdateViaPut(c, CedarResourceType.TEMPLATE, tid, folderId, content, verbatim,
        c.getIfMatchHeader(), allowBreakingUpdateParam.orElse(false));
    return negotiateArtifactResponse(artifactResponse, CedarResourceType.TEMPLATE);
  }

  @PATCH
  @Timed
  @Path("/{id}")
  @Consumes(org.metadatacenter.constant.HttpConstants.CONTENT_TYPE_APPLICATION_MERGE_PATCH_JSON)
  @Produces(jakarta.ws.rs.core.MediaType.APPLICATION_JSON)
  @Operation(summary = "Change the name, description or open state of a template", description = "Set schema:name and/or schema:description, or expose the template through OpenView, or "
      + "withdraw it, with {\"isOpen\": true} or {\"isOpen\": false}. Use the ETag returned by GET /templates/{id}/details.",
      tags = {"Templates", "OpenView"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "The new name and/or description, or the OpenView state", required = true,
      content = @Content(schema = @Schema(ref = "#/components/schemas/ResourceStatePatch")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The template, with its new OpenView state",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactRecord")),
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
  public Response patchTemplate(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    if (c.request().getRequestBody().asJson() == null
        || !c.request().getRequestBody().asJson().has("isOpen")) {
      return renameResource(CedarResourceType.TEMPLATE, id, c);
    }
    return patchArtifactOpenState(CedarResourceType.TEMPLATE, id, c);
  }

  @DELETE
  @Timed
  @Path("/{id}")
  @Operation(summary = "Delete a template", description = "Conditionally delete a template using its current ETag. "
      + "CEDAR durably records an accepted deletion before removing content and automatically resumes any interrupted "
      + "workspace-graph or search-index cleanup.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @ApiResponses({
      @ApiResponse(responseCode = "202", description = "The deletion is recorded and will be completed without the "
              + "caller. Either the artifact server did not confirm it, by an outage or no answer, and it is sent "
              + "again until it is answered, or the content is deleted and the workspace-graph or search-index "
              + "cleanup is still pending. The body says which.",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactDeletionAccepted"))),
      @ApiResponse(responseCode = "204", description = "Deletion completed across content and downstream stores"),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response deleteTemplate(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.TEMPLATE, id);

    c.must(c.user()).have(CedarPermission.TEMPLATE_DELETE);
    CedarTemplateId tid = CedarTemplateId.build(id);

    return executeArtifactDelete(c, CedarResourceType.TEMPLATE, tid);
  }

  @GET
  @Timed
  @Path("/{id}/permissions")
  @Operation(summary = "Get permissions of a template", description = "Get permissions of a template.", tags = {"Templates", "Permissions"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The template's permissions",
          content = @Content(schema = @Schema(implementation = CedarNodePermissionsWithExtract.class)),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getTemplatePermissions(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.TEMPLATE, id);

    c.must(c.user()).have(CedarPermission.TEMPLATE_READ);
    CedarTemplateId tid = CedarTemplateId.build(id);

    return generateResourcePermissionsResponse(c, tid);
  }

  @PUT
  @Timed
  @Path("/{id}/permissions")
  @Operation(summary = "Update permissions of a template", description = "Update permissions of a template.", tags = {"Templates", "Permissions"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "Complete replacement for the template's direct grants.", required = true,
      content = @Content(schema = @Schema(ref = "#/components/schemas/ResourceAclUpdateRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The template's updated permissions",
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
  public Response updateTemplatePermissions(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.TEMPLATE, id);

    c.must(c.user()).have(CedarPermission.TEMPLATE_UPDATE);
    CedarTemplateId tid = CedarTemplateId.build(id);

    return updateResourcePermissions(c, tid);
  }

  @GET
  @Timed
  @Path("/{id}/report")
  @Operation(summary = "Get report of a template", description = "Get report of a template.", tags = {"Templates", "Resource Report", "Versioning"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The template's report",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactReport"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getTemplateReport(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.TEMPLATE, id);

    c.must(c.user()).have(CedarPermission.TEMPLATE_READ);
    CedarTemplateId tid = CedarTemplateId.build(id);

    return generateArtifactReportResponse(c, tid);
  }

  @GET
  @Timed
  @Path("/{id}/versions")
  @Operation(summary = "Get a list of versions of a template", description = "Get a list of versions of a template.", tags = {"Templates", "Resource Report", "Versioning"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The template's versions the caller can read, newest first",
          content = @Content(schema = @Schema(ref = "#/components/schemas/VersionListResponse"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getTemplateVersions(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.TEMPLATE, id);

    c.must(c.user()).have(CedarPermission.TEMPLATE_READ);
    CedarTemplateId tid = CedarTemplateId.build(id);

    return generateNodeVersionsResponse(c, tid);
  }

  @GET
  @Timed
  @Path("/{id}/references")
  @Operation(summary = "List metadata instances based on a template",
      description = "Return metadata instances based on this template. Only instances the caller can read are "
          + "listed (up to 50); unreadable instances are counted in restrictedCount without disclosing their "
          + "identifiers, names, or locations.",
      tags = {"Templates", "Resource Report"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Permission-scoped template instances",
          content = @Content(schema = @Schema(implementation = TemplateReferencesResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Reference inventory unavailable"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getTemplateReferences(
      @Parameter(description = "Template identifier.", required = true) @PathParam(PP_ID) String id)
      throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.TEMPLATE, id);
    c.must(c.user()).have(CedarPermission.TEMPLATE_READ);
    CedarTemplateId tid = CedarTemplateId.build(id);
    userMustHaveCapabilityOnArtifact(c, tid, ResourceCapability.READ_RESOURCE);

    String url = cedarConfig.getServers().getArtifact().getBase().replaceAll("/$", "")
        + "/templates/deletion-references";
    Set<String> uniqueIds = new LinkedHashSet<>();
    try {
      String request = JsonMapper.STRICT_MAPPER.writeValueAsString(
          List.of(linkedDataUtil.resourceRequestId(tid.getId())));
      try (var response = new ArtifactServiceClient(cedarConfig).post(url, c, request, HttpTimeouts.BATCH)) {
        int status = response.getCode();
        String body = response.getEntity() == null ? "" : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        if (status != 200) {
          return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
              .errorKey(CedarErrorKey.TEMPLATE_NOT_FOUND)
              .message("Unable to verify template references")
              .build();
        }
        JsonNode root = JsonMapper.STRICT_MAPPER.readTree(body);
        JsonNode list = root == null ? null : root.get(tid.getId());
        if (list == null || !list.isArray()) {
          return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
              .errorKey(CedarErrorKey.TEMPLATE_NOT_FOUND)
              .message("Invalid reference inventory from artifact service")
              .build();
        }
        for (JsonNode entry : list) {
          if (entry != null && entry.isTextual() && !entry.asText().isBlank()) {
            uniqueIds.add(entry.asText());
          }
        }
      }
    } catch (Exception e) {
      return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
          .errorKey(CedarErrorKey.TEMPLATE_NOT_FOUND)
          .message("Unable to verify template references")
          .build();
    }

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);
    Map<String, RecursiveFolderDeletion.OutsideInstance> readable =
        RecursiveFolderResource.resolveReadableOutsideInstances(folderSession, permissionSession, uniqueIds);
    Comparator<RecursiveFolderDeletion.OutsideInstance> order = Comparator
        .comparing((RecursiveFolderDeletion.OutsideInstance o) -> o.name() == null ? "" : o.name(), String.CASE_INSENSITIVE_ORDER)
        .thenComparing(RecursiveFolderDeletion.OutsideInstance::id);
    List<RecursiveFolderDeletion.OutsideInstance> accessible = new ArrayList<>();
    for (String refId : uniqueIds) {
      RecursiveFolderDeletion.OutsideInstance found = readable.get(refId);
      if (found != null) accessible.add(found);
    }
    accessible.sort(order);
    long restrictedCount = uniqueIds.size() - accessible.size();
    List<RecursiveFolderDeletion.OutsideInstance> capped = accessible.size() <= RecursiveFolderDeletion.MAX_OUTSIDE_INSTANCES
        ? List.copyOf(accessible)
        : List.copyOf(accessible.subList(0, RecursiveFolderDeletion.MAX_OUTSIDE_INSTANCES));
    return Response.ok(new TemplateReferencesResponse(uniqueIds.size(), restrictedCount, capped))
        .header("Cache-Control", "no-store")
        .build();
  }

  @PATCH
  @Timed
  @Path("/{id}/permissions")
  @Consumes(MediaType.APPLICATION_JSON)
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
    return transferResourceOwnership(CedarResourceType.TEMPLATE, id);
  }

  @jakarta.ws.rs.PATCH
  @Timed
  @Path("/{id}/publication")
  @Operation(summary = "Publish artifact.", description = "Publish artifact. The 'bibo:status' of the artifact will be changed from 'bibo:draft' to "
          + "'bibo:published'. The 'pav:version' will be also set. Send the ETag returned by GET /templates/{id} in If-Match.",
      tags = {"Validation", "Command", "Versioning"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "Info about the publishing process", required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.PublishArtifactRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The published artifact",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactRecord")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Only the artifact's owner may publish it, whatever role another user holds "
              + "(versioningOnlyByOwner). A caller who cannot read the artifact, or lacks the permission to "
              + "update artifacts of its type, is also refused."),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response publishArtifact(@PathParam(PP_ID) String id) throws CedarException {
    return operationResource(new CommandVersionResource(cedarConfig)).publishArtifact("templates", id);
  }

  @jakarta.ws.rs.PATCH
  @Timed
  @Path("/{id}/version")
  @Operation(summary = "Renumber a draft template", description = "Change the semantic version ('pav:version') of the head draft of a template series without publishing it. "
          + "Refuses published artifacts, drafts with a successor, and versions not strictly greater than the published predecessor's version. "
          + "Send the ETag returned by GET /templates/{id} in If-Match.",
      tags = {"Command", "Versioning"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "Target version for the head draft", required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.RenumberDraftRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The renumbered draft template",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactRecord")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Invalid version, version not above predecessor, or artifact is published"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Only the artifact's owner may renumber its draft, whatever role another user holds "
              + "(versioningOnlyByOwner). A caller who cannot read or update the artifact, or lacks the permission to "
              + "update artifacts of its type, is also refused."),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The draft has a successor or another lifecycle transition conflicted"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response renumberDraft(@PathParam(PP_ID) String id) throws CedarException {
    return operationResource(new CommandVersionResource(cedarConfig)).renumberDraft("templates", id);
  }
  @PATCH
  @Timed
  @Path("/{id}/annotations")
  @Operation(summary = "Set the DOI of an artifact", description = "Set the DOI annotation of an artifact. The user must have the updateResource capability on the artifact. The "
          + "resource type must support DOIs, and an existing DOI can not be altered. Send the ETag returned by GET /templates/{id} in If-Match.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "The artifact and the DOI to record", required = true,
      content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.SetDoiRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The artifact, carrying its DOI",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactRecord")),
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
  public Response setDOI(@PathParam(PP_ID) String id) throws CedarException {
    return operationResource(new CommandAnnotationsResource(cedarConfig)).setDOI("templates", id);
  }
}
