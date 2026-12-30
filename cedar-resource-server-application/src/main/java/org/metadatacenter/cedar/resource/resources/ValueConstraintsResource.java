package org.metadatacenter.cedar.resource.resources;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.cedar.resource.resources.swaggermodel.TermVerificationResponse;
import org.metadatacenter.cedar.resource.resources.swaggermodel.ValueConstraintDiffResponse;
import org.metadatacenter.cedar.resource.resources.swaggermodel.ValueConstraintExpansionResponse;
import org.metadatacenter.cedar.resource.resources.swaggermodel.ValueConstraintReferencesResponse;
import org.metadatacenter.cedar.resource.resources.swaggermodel.ValueConstraintTermSelector;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarObjectNotFoundException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.server.ResourceAccess;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapabilityPolicy;
import org.metadatacenter.server.security.model.user.CedarUser;
import java.util.LinkedHashMap;
import java.util.Map;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.security.model.auth.CedarNodePermissionsWithExtract;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.util.artifact.ValueConstraintComposition;
import org.metadatacenter.util.artifact.ValueConstraintDocument;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.HttpTimeouts;
import org.metadatacenter.util.http.ValueConstraintQuery;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.util.json.JsonMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.metadatacenter.cedar.resource.resources.ValueConstraintEvaluation.QP_ACTIVE_ONLY;
import static org.metadatacenter.cedar.resource.resources.ValueConstraintEvaluation.QP_AGAINST;
import static org.metadatacenter.cedar.resource.resources.ValueConstraintEvaluation.QP_COUNT;
import static org.metadatacenter.cedar.resource.resources.ValueConstraintEvaluation.QP_FILTER;
import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.CedarQueryParameters.QP_COMPACT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_FOLDER_ID;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LANG;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LIMIT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_OFFSET;
import static org.metadatacenter.constant.CedarQueryParameters.QP_VERBATIM;
import static org.metadatacenter.constant.CedarQueryParameters.QP_VERSION;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

/**
 * Standalone value constraints, following the conventions of {@link TemplateFieldsResource}. Every request
 * is authenticated, checked for the value-constraint permission it needs and, for an existing artifact,
 * for the caller's capability on it. Documents are stored and read through the artifact server; the graph
 * records folders, grants and versions exactly as it does for a field.
 *
 * <p>Writes to a definition are accepted only while the deployment's {@code definitionWrites} switch is
 * on. With it on, a client can create a draft, replace a draft under If-Match, and change a draft's name
 * or description. A published value constraint is never changed, and its version, status and predecessor
 * are never changed by replacement. Only the version commands can publish or start a successor draft.
 * Deletion requires the current revision and an authoritative reference check. Reads, sharing and ownership transfer work whatever the switch says.
 *
 * <p>JSON and YAML use the same reader, renderer and compact-read rules as the other schema artifacts.
 */
@Path("/value-constraints")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Value Constraints")
@SecurityRequirement(name = "api_key")
public class ValueConstraintsResource extends AbstractResourceServerResource {

  private static final String BOOLEAN_EXAMPLE =
      "Datatype-only YAML example. Defaults and requiredness belong to the field."
      + "\n\n```yaml\ntype: value-constraint\nname: Binary observation\nmodelVersion: 1.7.0\ndatatype: xsd:boolean\n```";

  private static final CedarResourceType VALUE_CONSTRAINT = CedarResourceType.VALUE_CONSTRAINT;
  private static final Pattern UUID = Pattern.compile(
      "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

  public ValueConstraintsResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @POST
  @Timed
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Consumes({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Operation(summary = "Create a value constraint", description = "Create a draft value constraint at version 0.0.1. "
      + "The body can be JSON, or YAML in the full or minimal form, selected via the Content-Type header. The compact "
      + "form is refused. The response is JSON or YAML. Refused with 403 unless the deployment enables value-constraint "
      + "definition writes.")
  @RequestBody(description = "The value constraint to be created. "
      + BOOLEAN_EXAMPLE, required = true,
      content = @Content(schema = @Schema(implementation = ValueConstraintDocument.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "201", description = "The created value constraint",
          content = @Content(schema = @Schema(ref = "#/components/schemas/StoredValueConstraint")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Forbidden, or value-constraint definition writes are disabled"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The Accept header admits no representation of a value constraint this server can produce"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response createValueConstraint(
      @Parameter(description = "Folder identifier. The value constraint will be created in this folder. The user must "
          + "have the createInFolder capability on the folder. If not provided, it is created in the user's home folder.")
      @QueryParam(QP_FOLDER_ID) Optional<String> folderId,
      @Parameter(description = "Not supported on write operations.")
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      @Parameter(hidden = true) String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_CREATE);
    rejectCompactOnWriteOperations(compactParam);
    if (!cedarConfig.getValueConstraintFeatures().isDefinitionWrites()) {
      return writesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
    }
    if (negotiatedArtifactResponseType().isEmpty()) return notAcceptableArtifactFormatResponse();
    String content = artifactRequestBodyAsJson(requestBody, VALUE_CONSTRAINT);
    Response created = executeResourceCreationOnArtifactServerAndGraphDb(c, VALUE_CONSTRAINT, Optional.empty(), folderId,
        content);
    return negotiateArtifactResponse(created, VALUE_CONSTRAINT);
  }

  @GET
  @Timed
  @Path("/{id}")
  @Parameter(name = "format", in = io.swagger.v3.oas.annotations.enums.ParameterIn.QUERY,
      description = "Output representation; overrides Accept. JSON, JSON-LD and YAML are supported. RDF N-Quads returns 406. "
          + "Unknown or repeated values return 400.",
      schema = @Schema(type = "string", allowableValues = {"jsonld", "json", "yaml", "rdf-nquad"}))
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Parameter(name = "If-None-Match", in = io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER,
      description = "A matching representation tag returns 304.")
  @Operation(summary = "Get a value constraint", description = "Get a value constraint as JSON or YAML. With "
      + "exact_version, get only the published revision with exactly this identifier and that version. A draft, "
      + "another version, a blank, repeated or malformed selector, and a selector sent with version all answer the "
      + "same 404, once the caller is shown to be able to read the value constraint, so the answer never says "
      + "which revisions exist. The representation and If-None-Match are negotiated as for any read.")
  @ApiResponses({
      @ApiResponse(responseCode = "304", description = "The selected representation is unchanged"),
      @ApiResponse(responseCode = "200", description = "A value constraint",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ValueConstraintRead")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "No value constraint has this identifier, or, with exact_version, none of its published "
              + "revisions has that version"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The requested representation is not supported for a value constraint"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findValueConstraint(
      @Parameter(description = "Value constraint identifier. Example: https://repo.metadatacenter.org/value-constraints/"
          + "10000000-0000-4000-8000-000000000001", required = true)
      @PathParam(PP_ID) String id,
      @Parameter(description = "Use the compact YAML representation for reading.")
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      @Parameter(description = "The exact published version to read, such as 1.2.2. Only the published revision with "
          + "this identifier and version is answered.", schema = @Schema(type = "string", example = "1.2.2"))
      @QueryParam(ValueConstraintQuery.EXACT_VERSION) Optional<String> exactVersionParam,
      @jakarta.ws.rs.core.Context jakarta.ws.rs.core.Request request) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    userMustHaveCapabilityOnArtifact(c, vid, ResourceCapability.READ_RESOURCE);
    // The selector is read from the raw query, since a blank or repeated value must not fall through to an
    // ordinary read of the latest revision.
    List<String> selectors = uriInfo.getQueryParameters().get(ValueConstraintQuery.EXACT_VERSION);
    if (selectors != null) {
      boolean valid = selectors.size() == 1 && !selectors.get(0).isBlank()
          && !uriInfo.getQueryParameters().containsKey(QP_VERSION);
      String version = valid ? selectors.get(0) : null;
      return conditionalRead(exactPublishedRevision(c, vid, version, compactParam.orElse(false)), request);
    }
    return conditionalRead(executeArtifactGetNegotiated(c, VALUE_CONSTRAINT, vid, compactParam), request);
  }

  /**
   * The published revision of {@code vid} at exactly {@code version}, in the representation the request negotiates.
   * Every revision that is not it, and a null version, which stands for an unusable selector, answers the same 404.
   */
  private Response exactPublishedRevision(CedarRequestContext c, CedarValueConstraintId vid, @Nullable String version,
                                          boolean compact) throws CedarException {
    if (version == null) {
      return exactRevisionNotFound(vid);
    }
    Optional<MediaType> representation;
    List<String> formats = uriInfo.getQueryParameters().get("format");
    if (formats != null) {
      String format = formats.size() == 1 ? formats.get(0) : "";
      representation = switch (format) {
        case "json", "jsonld" -> Optional.of(MediaType.APPLICATION_JSON_TYPE);
        case "yaml" -> Optional.of(ArtifactYamlTranscoder.APPLICATION_YAML_TYPE);
        case "rdf-nquad" -> Optional.empty();
        default -> throw new org.metadatacenter.exception.CedarBadRequestException(
            new org.metadatacenter.error.CedarErrorPack().errorKey(CedarErrorKey.INVALID_INPUT)
                .message("format must be one of jsonld, json or yaml, given once").parameter("format", format));
      };
    } else {
      representation = negotiatedArtifactResponseType();
    }
    if (representation.isEmpty()) {
      return notAcceptableArtifactFormatResponse();
    }
    String url = ValueConstraintEvaluation.exactVersionUrl(microserviceUrlUtil, vid, version);
    try (var upstream = new ArtifactServiceClient(cedarConfig).get(url, c)) {
      String body = upstream.getEntity() == null ? null
          : EntityUtils.toString(upstream.getEntity(), StandardCharsets.UTF_8);
      if (upstream.getCode() == 404) {
        return exactRevisionNotFound(vid);
      }
      if (upstream.getCode() != 200 || body == null) {
        return Response.status(upstream.getCode()).type(MediaType.APPLICATION_JSON_TYPE).entity(body).build();
      }
      JsonNode revision = JsonMapper.STRICT_MAPPER.readTree(body);
      // The artifact server answers only the exact published revision; a store that answered another is not trusted.
      if (!vid.getId().equals(revision.path("@id").asText()) || !version.equals(revision.path("pav:version").asText())
          || !"bibo:published".equals(revision.path("bibo:status").asText())) {
        return exactRevisionNotFound(vid);
      }
      String etag = upstream.getFirstHeader(HttpHeaders.ETAG) == null ? null
          : upstream.getFirstHeader(HttpHeaders.ETAG).getValue();
      if (ArtifactYamlTranscoder.isYaml(representation.get())) {
        return yamlArtifactResponse(vid, VALUE_CONSTRAINT, revision, etag, representation.get(), compact);
      }
      // Verify the full revision before stripping JSON-LD metadata for the plain JSON representation.
      if (formats != null && "json".equals(formats.get(0))) {
        revision = new org.metadatacenter.model.trimmer.JsonLdDocument(revision).asJson();
        etag = representationEtag(etag, "json");
      }
      CedarResponse.CedarResponseBuilder json = CedarResponse.ok().type(MediaType.APPLICATION_JSON)
          .header(HttpHeaders.VARY, HttpHeaders.ACCEPT).entity(revision);
      if (etag != null) {
        json.header(HttpHeaders.ETAG, etag);
      }
      return json.build();
    } catch (CedarException e) {
      throw e;
    } catch (Exception e) {
      throw new org.metadatacenter.exception.CedarProcessingException(e);
    }
  }

  private static Response exactRevisionNotFound(CedarValueConstraintId vid) {
    return CedarResponse.notFound()
        .id(vid)
        .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
        .message("No published value constraint revision has this identifier and version")
        .build();
  }

  @GET
  @Timed
  @Path("/{id}/download")
  @Parameter(name = "format", in = io.swagger.v3.oas.annotations.enums.ParameterIn.QUERY,
      description = "Output representation; overrides Accept. JSON, JSON-LD, YAML, fhir-r4 and fhir-r5 (for coded value constraints) "
          + "are supported. RDF N-Quads and FHIR export of non-coded constraints return 406. Unknown or repeated values return 400.",
      schema = @Schema(type = "string", allowableValues = {"jsonld", "json", "yaml", "rdf-nquad", "fhir-r4", "fhir-r5"}))
  @Parameter(name = "pin_extensions", in = io.swagger.v3.oas.annotations.enums.ParameterIn.QUERY,
      description = "For fhir-r4/fhir-r5 downloads, include CEDAR exact pin extensions (default true).",
      schema = @Schema(type = "boolean", defaultValue = "true"))
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml",
      ValueConstraintFhirExport.MEDIA_TYPE_FHIR_JSON})
  @Parameter(name = "If-None-Match", in = io.swagger.v3.oas.annotations.enums.ParameterIn.HEADER,
      description = "A matching representation tag returns 304.")
  @Operation(summary = "Download a value constraint", description = "Download a value constraint as a JSON, YAML, or FHIR R4/R5 ValueSet attachment.")
  @ApiResponses({
      @ApiResponse(responseCode = "304", description = "The selected representation is unchanged"),
      @ApiResponse(responseCode = "200", description = "The value constraint as an attachment",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ValueConstraintRead")),
          headers = @Header(name = "Content-Disposition", description = "The response is an attachment named after the "
              + "value constraint's identifier.", schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The requested representation is not supported for a value constraint"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response downloadValueConstraint(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id,
      @Parameter(description = "Use the compact YAML representation for reading.")
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    userMustHaveCapabilityOnArtifact(c, vid, ResourceCapability.READ_RESOURCE);
    var fhirFormat = ValueConstraintFhirExport.requestedFhirFormat(uriInfo.getQueryParameters());
    if (fhirFormat.isPresent()) {
      Boolean includePinExt = ValueConstraintFhirExport.parsePinExtensions(uriInfo.getQueryParameters());
      if (includePinExt == null) {
        return ValueConstraintEvaluation.invalidParameter(
            ValueConstraintFhirExport.QP_PIN_EXTENSIONS, "pin_extensions must be true or false");
      }
      String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(VALUE_CONSTRAINT, vid);
      ValueConstraintCommandSource.Answer ans;
      try {
        ans = ValueConstraintEvaluation.read(cedarConfig, c, url);
      } catch (java.io.IOException e) {
        throw new org.metadatacenter.exception.CedarProcessingException(e);
      }
      if (ans.status() == 404) {
        return CedarResponse.notFound().id(vid).errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
            .message("Value constraint not found").build();
      }
      if (ans.status() != 200 || ans.body() == null) {
        return CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.fromStatusCode(ans.status())).build();
      }
      com.fasterxml.jackson.databind.JsonNode parsed;
      try {
        parsed = JsonMapper.STRICT_MAPPER.readTree(ans.body());
      } catch (java.io.IOException e) {
        throw new org.metadatacenter.exception.CedarProcessingException(e);
      }
      if (!(parsed instanceof com.fasterxml.jackson.databind.node.ObjectNode storedJson)) {
        return CedarResponse.internalServerError().errorKey(CedarErrorKey.INVALID_DATA)
            .message("Stored value constraint is not a JSON object").build();
      }
      String stem = java.util.Objects.requireNonNull(linkedDataUtil.getUUID(vid.getId(), VALUE_CONSTRAINT));
      return ValueConstraintFhirExport.exportStored(
          cedarConfig, c, microserviceUrlUtil, storedJson, stem, fhirFormat.get(), includePinExt);
    }
    return downloadArtifact(c, VALUE_CONSTRAINT, vid, compactParam);
  }

  @GET
  @Timed
  @Path("/{id}/details")
  @Operation(summary = "Get details of a value constraint", description = "Get details of a value constraint.",
      tags = {"Value Constraints", "Resource Details"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The value constraint's details",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactDetails")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findValueConstraintDetails(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id)
      throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    return getDetails(c, vid);
  }

  @PUT
  @Timed
  @Path("/{id}")
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Consumes({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Operation(summary = "Replace or create a value constraint", description = "Replace a draft value constraint, sending "
      + "the ETag returned by GET in If-Match, or create a draft at a new identifier without If-Match. The body can be "
      + "JSON, or YAML in the full or minimal form. A published value constraint can not be replaced, and replacement "
      + "can not change the version, status or predecessor. Verbatim writes are not offered. Refused with 403 unless "
      + "the deployment enables value-constraint definition writes.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatchForCreateOrReplace"))
  @RequestBody(description = "The complete value constraint", required = true,
      content = @Content(schema = @Schema(implementation = ValueConstraintDocument.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The replaced value constraint",
          content = @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(ref = "#/components/schemas/ArtifactRecord")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "201", description = "A value constraint created with the supplied identifier",
          content = @Content(schema = @Schema(ref = "#/components/schemas/StoredValueConstraint")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Forbidden, or value-constraint definition writes are disabled"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The Accept header admits no representation of a value constraint this server can produce"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response updateValueConstraint(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id,
      @Parameter(description = "Folder identifier, used when the request creates the value constraint.")
      @QueryParam(QP_FOLDER_ID) Optional<String> folderId,
      @Parameter(description = "Not supported on write operations.")
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      @Parameter(description = "Not offered for value constraints; any true value is refused.")
      @QueryParam(QP_VERBATIM) Optional<Boolean> verbatimParam,
      @Parameter(hidden = true) String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    rejectCompactOnWriteOperations(compactParam);
    if (verbatimParam != null && verbatimParam.isPresent() && verbatimParam.get()) {
      // A verbatim write may replace a published document. That would change a locked definition, so it is
      // not offered until a reviewed repair path for value constraints exists.
      return CedarResponse.badRequest()
          .id(vid)
          .errorKey(CedarErrorKey.VERBATIM_WRITE_REFUSED)
          .message("Verbatim writes are not offered for value constraints; nothing was written")
          .build();
    }
    if (!cedarConfig.getValueConstraintFeatures().isDefinitionWrites()) {
      return writesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
    }
    if (negotiatedArtifactResponseType().isEmpty()) return notAcceptableArtifactFormatResponse();
    String content = artifactRequestBodyAsJson(requestBody, VALUE_CONSTRAINT);
    // The shared path checks the type permission for a replacement or a creation, If-Match, the caller's
    // capability on the artifact or the folder, the published-status lock and the lifecycle fields.
    Response written = executeResourceCreateOrUpdateViaPut(c, VALUE_CONSTRAINT, vid, folderId, content, false);
    return negotiateArtifactResponse(written, VALUE_CONSTRAINT);
  }

  @PATCH
  @Timed
  @Path("/{id}")
  @Consumes(HttpConstants.CONTENT_TYPE_APPLICATION_MERGE_PATCH_JSON)
  @Produces(MediaType.APPLICATION_JSON)
  @Operation(summary = "Change the name, description or open state of a value constraint", description = "Set schema:name and/or "
      + "schema:description of a draft value constraint. Use the ETag returned by GET /value-constraints/{id}. "
      + "For OpenView send isOpen alone with the ETag from /details. Only changes to draft content "
      + "require definition writes to be enabled.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "The new name and/or description, or isOpen alone", required = true,
      content = @Content(schema = @Schema(ref = "#/components/schemas/ResourceStatePatch")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The value constraint, renamed",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactRecord")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The body is not a name and/or description, or the value constraint is published"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Forbidden, or value-constraint definition writes are disabled"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response patchValueConstraint(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id)
      throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    JsonNode patch = c.request().getRequestBody().asJson();
    if (patch != null && patch.has("isOpen")) {
      return patchArtifactOpenState(VALUE_CONSTRAINT, vid.getId(), c);
    }
    if (!cedarConfig.getValueConstraintFeatures().isDefinitionWrites()) {
      return writesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
    }
    // The shared rename checks the update permission, the caller's capability, If-Match and the
    // published-status lock, and writes through the same replacement path as PUT.
    return renameResource(VALUE_CONSTRAINT, vid.getId(), c);
  }

  @DELETE
  @Timed
  @Path("/{id}")
  @Operation(summary = "Delete an unused value constraint revision", tags = {"Value Constraints"},
      description = "Requires delete access and If-Match. A saved dependency or successor prevents deletion.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @ApiResponses({
      @ApiResponse(responseCode = "202", description = "Deletion recorded. Content removal or cleanup is pending.",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactDeletionAccepted"))),
      @ApiResponse(responseCode = "204", description = "Revision deleted"),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Deletion not permitted"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Revision not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Revision in use"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response deleteValueConstraint(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id)
      throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_DELETE);
    if (!cedarConfig.getValueConstraintFeatures().isDefinitionWrites()) {
      userMustHaveCapabilityOnArtifact(c, vid, ResourceCapability.DELETE_RESOURCE);
      return writesDisabled(CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED);
    }
    return executeArtifactDelete(c, VALUE_CONSTRAINT, vid);
  }

  @GET
  @Timed
  @Path("/{id}/permissions")
  @Operation(summary = "Get permissions of a value constraint", description = "Get permissions of a value constraint.",
      tags = {"Value Constraints", "Permissions"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The value constraint's permissions",
          content = @Content(schema = @Schema(implementation = CedarNodePermissionsWithExtract.class)),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getValueConstraintPermissions(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id)
      throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    return generateResourcePermissionsResponse(c, vid);
  }

  @PUT
  @Timed
  @Path("/{id}/permissions")
  @Operation(summary = "Update permissions of a value constraint", description = "Update permissions of a value "
      + "constraint.", tags = {"Value Constraints", "Permissions"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "Complete replacement for the value constraint's direct grants.", required = true,
      content = @Content(schema = @Schema(ref = "#/components/schemas/ResourceAclUpdateRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The value constraint's updated permissions",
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
  public Response updateValueConstraintPermissions(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id)
      throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_UPDATE);
    return updateResourcePermissions(c, vid);
  }

  @PATCH
  @Timed
  @Path("/{id}/permissions")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Transfer ownership of a value constraint", description = "Change the owner using the "
      + "permissions ETag in If-Match.", tags = {"Value Constraints", "Permissions"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(required = true, content = @Content(schema = @Schema(
      implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.TransferOwnershipRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Updated permissions",
          content = @Content(schema = @Schema(implementation = CedarNodePermissionsWithExtract.class)),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", description = "Invalid owner or request body", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "401", description = "Unauthorized", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "403", description = "Forbidden", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "404", description = "Resource not found", content = @Content(schema = @Schema(implementation = CedarError.class))),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", description = "Internal server error", content = @Content(schema = @Schema(implementation = CedarError.class)))
  })
  public Response transferValueConstraintOwnership(@PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    // The shared transfer checks the transferOwnership capability and the permissions ETag.
    return transferResourceOwnership(VALUE_CONSTRAINT, vid.getId());
  }

  @GET
  @Timed
  @Path("/{id}/report")
  @Operation(summary = "Get report of a value constraint", description = "Get report of a value constraint.",
      tags = {"Value Constraints", "Resource Report", "Versioning"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The value constraint's report",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactReport"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getValueConstraintReport(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id)
      throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    return generateArtifactReportResponse(c, vid);
  }

  @GET
  @Timed
  @Path("/{id}/versions")
  @Operation(summary = "Get a list of versions of a value constraint", description = "Get a list of versions of a value "
      + "constraint.", tags = {"Value Constraints", "Resource Report", "Versioning"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The value constraint's versions the caller can read, newest first",
          content = @Content(schema = @Schema(ref = "#/components/schemas/VersionListResponse"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getValueConstraintVersions(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id)
      throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    return generateNodeVersionsResponse(c, vid);
  }

  @GET
  @Timed
  @Path("/{id}/references")
  @Operation(summary = "List saved schemas referencing a value constraint",
      description = "Return saved fields, elements, templates and value constraints that bind or reference this "
          + "value-constraint revision. Only schemas the caller can read are listed; unreadable dependents are "
          + "counted in restrictedCount without disclosing their identifiers or names.",
      tags = {"Value Constraints", "Resource Report"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Permission-scoped referencing schemas",
          content = @Content(schema = @Schema(implementation = ValueConstraintReferencesResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Reference inventory unavailable"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getValueConstraintReferences(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id)
      throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    userMustHaveCapabilityOnArtifact(c, vid, ResourceCapability.READ_RESOURCE);

    String encodedPathId = URLEncoder.encode(linkedDataUtil.resourcePathId(VALUE_CONSTRAINT, vid.getId()),
        StandardCharsets.UTF_8);
    String url = cedarConfig.getServers().getArtifact().getBase().replaceAll("/$", "")
        + "/value-constraints/" + encodedPathId + "/references";

    List<String> rawIds = new ArrayList<>();
    try (var response = new ArtifactServiceClient(cedarConfig).get(url, c, HttpTimeouts.BATCH)) {
      int status = response.getCode();
      String body = response.getEntity() == null ? "" : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
      if (status == 404) {
        throw new CedarObjectNotFoundException("No value constraint has this identifier")
            .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
            .parameter("id", id);
      }
      if (status != 200) {
        return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
            .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
            .message("Unable to verify value constraint references")
            .build();
      }
      JsonNode root = JsonMapper.STRICT_MAPPER.readTree(body);
      JsonNode list = root == null ? null : root.get("references");
      if (list == null || !list.isArray()) {
        return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
            .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
            .message("Invalid reference inventory from artifact service")
            .build();
      }
      for (JsonNode entry : list) {
        if (entry != null && entry.isTextual() && !entry.asText().isBlank()) {
          rawIds.add(entry.asText());
        }
      }
    } catch (CedarException e) {
      throw e;
    } catch (Exception e) {
      return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
          .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
          .message("Unable to verify value constraint references")
          .build();
    }

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);
    // One graph read settles existence and the caller's authority for every referrer, as a search page is
    // authorized, and one more reads the metadata of the readable ones. A referrer the graph does not hold, or the
    // caller can not read, is counted as restricted and disclosed in no other way.
    Map<String, CedarUntypedArtifactId> candidates = new LinkedHashMap<>();
    for (String refId : rawIds) {
      CedarUntypedArtifactId artifactId = CedarUntypedArtifactId.build(refId);
      if (artifactId != null) {
        candidates.putIfAbsent(refId, artifactId);
      }
    }
    Map<String, ResourceAccess> access = candidates.isEmpty() ? Map.of()
        : permissionSession.getResourceAccess(new ArrayList<CedarFilesystemResourceId>(candidates.values()));
    CedarUser caller = c.requireCedarUser();
    List<CedarArtifactId> readableIds = new ArrayList<>();
    for (Map.Entry<String, CedarUntypedArtifactId> candidate : candidates.entrySet()) {
      ResourceAccess facts = access.get(candidate.getKey());
      if (facts != null && ResourceCapabilityPolicy.evaluate(facts.authority(), facts.context(), caller)
          .contains(ResourceCapability.READ_RESOURCE)) {
        readableIds.add(candidate.getValue());
      }
    }
    Map<String, FolderServerArtifact> artifacts = readableIds.isEmpty() ? Map.of()
        : folderSession.findArtifactsByIds(readableIds);
    List<ValueConstraintReferencesResponse.ReferencingSchema> readable = new ArrayList<>();
    int restricted = 0;
    for (String refId : rawIds) {
      FolderServerArtifact artifact = artifacts.get(refId);
      if (artifact == null) {
        restricted++;
        continue;
      }
      String version = null;
      String status = null;
      if (artifact instanceof FolderServerSchemaArtifact schemaArtifact) {
        version = schemaArtifact.getVersion() != null ? schemaArtifact.getVersion().getValue() : null;
        status = schemaArtifact.getPublicationStatus() != null ? schemaArtifact.getPublicationStatus().getValue() : null;
      }
      readable.add(new ValueConstraintReferencesResponse.ReferencingSchema(
          artifact.getId(),
          artifact.getType().getValue(),
          artifact.getName(),
          version,
          status));
    }
    return Response.ok(new ValueConstraintReferencesResponse(rawIds.size(), restricted, readable))
        .header("Cache-Control", "no-store")
        .build();
  }

  @GET
  @Timed
  @Path("/{id}/expand")
  @Operation(summary = "List the terms a coded value constraint admits",
      description = "Expand a saved coded value constraint, whose datatype is iri, into one page of the terms it "
          + "admits. Every reference it states, at any depth, is resolved as the exact published revision it "
          + "identifies, whether or not the caller may read that revision. The answer holds only terms, never the "
          + "identity or metadata of a dependency. The terminology server evaluates the rules from local "
          + "terminology snapshots alone, and its answer is returned unchanged. A source it does not hold makes the "
          + "answer unavailable, with diagnostics that say why.",
      tags = {"Value Constraints"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of the expansion, or why it is unavailable",
          content = @Content(schema = @Schema(implementation = ValueConstraintExpansionResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The value constraint is not coded, a reference it states does not resolve, limit or count "
              + "is outside 1 to 200, limit and count differ, offset is negative, or lang is malformed"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The caller may not read the value constraint, or a revision it references is not available"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The value constraint, a revision it references or the terminology server can not be reached"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response expandValueConstraint(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id,
      @Parameter(description = "Keeps only the terms whose displayed label, IRI or code contains this text, "
          + "ignoring case.")
      @QueryParam(QP_FILTER) Optional<String> filter,
      @Parameter(description = "The most members to return, from 1 to 200. Defaults to 50.",
          schema = @Schema(type = "integer", minimum = "1", maximum = "200", defaultValue = "50"))
      @QueryParam(QP_LIMIT) Optional<Integer> limit,
      @Parameter(description = "Another name for limit, from 1 to 200. A request that sends both must give them "
          + "the same value.", schema = @Schema(type = "integer", minimum = "1", maximum = "200"))
      @QueryParam(QP_COUNT) Optional<Integer> count,
      @Parameter(description = "How many members of the ordered expansion to skip. Defaults to 0.",
          schema = @Schema(type = "integer", minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offset,
      @Parameter(description = "Leaves out every term its source marks obsolete. It only narrows what the value "
          + "constraint admits. Defaults to false.")
      @QueryParam(QP_ACTIVE_ONLY) Optional<Boolean> activeOnly,
      @Parameter(description = "A BCP-47 language tag, such as fr. Each member displays its label in that language "
          + "when its release holds one.")
      @QueryParam(QP_LANG) Optional<String> lang) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = readableValueConstraint(c, id);
    ValueConstraintEvaluation.ExpansionQuery query = new ValueConstraintEvaluation.ExpansionQuery(
        filter.orElse(null), limit.orElse(null), count.orElse(null), offset.orElse(null), activeOnly.orElse(null),
        lang.orElse(null));
    Response refusal = query.refusal();
    if (refusal != null) return refusal;
    try {
      return ValueConstraintEvaluation.evaluate(cedarConfig, "value-constraints/expand",
          query.request(codedRules(c, vid)));
    } catch (SchemaBindingWrite.Refusal e) {
      return e.response;
    }
  }

  @POST
  @Timed
  @Path("/{id}/validate-term")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Check whether a coded value constraint admits a term",
      description = "Check one term against a saved coded value constraint, whose datatype is iri. Identify the "
          + "term by termIri, or by system and code with an optional version. References are resolved as for "
          + "expansion, and the terminology server's verification is returned unchanged. An unavailable release or "
          + "outage answers unavailable, never failed.",
      tags = {"Value Constraints"})
  @RequestBody(required = true, content = @Content(schema = @Schema(implementation = ValueConstraintTermSelector.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The verification",
          content = @Content(schema = @Schema(implementation = TermVerificationResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The body is not exactly one term selector, the term identifier is malformed, the value "
              + "constraint is not coded, or a reference it states does not resolve"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The caller may not read the value constraint, or a revision it references is not available"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The value constraint, a revision it references or the terminology server can not be reached"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response validateTermAgainstValueConstraint(
      @Parameter(description = "Value constraint identifier.", required = true) @PathParam(PP_ID) String id,
      @Parameter(hidden = true) String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId vid = readableValueConstraint(c, id);
    try {
      ObjectNode selector = ValueConstraintEvaluation.termSelector(requestBody);
      return ValueConstraintEvaluation.evaluate(cedarConfig, "bioportal/validate-term",
          ValueConstraintEvaluation.verificationRequest(selector, codedRules(c, vid)));
    } catch (SchemaBindingWrite.Refusal e) {
      return e.response;
    }
  }

  @GET
  @Timed
  @Path("/{id}/diff")
  @Operation(summary = "Compare the terms two coded value constraints admit",
      description = "Report how the terms this value constraint admits differ from those the value constraint named "
          + "by against admits. The comparison runs from against to this one: against is the before side and the "
          + "value constraint in the path is the after side. GET /value-constraints/{v2}/diff?against={v1} "
          + "therefore lists as added the terms v2 admits that v1 does not, and as removed the terms v1 admits that "
          + "v2 does not. The caller must be able to read both, and both must be coded. References are resolved as "
          + "for expansion, and the terminology server's diff is returned unchanged.",
      tags = {"Value Constraints", "Versioning"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The difference, from against (before) to this value "
          + "constraint (after), or why it is unavailable",
          content = @Content(schema = @Schema(implementation = ValueConstraintDiffResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "against is missing, either value constraint is not coded, a reference does not resolve, "
              + "or lang is malformed"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The caller may not read one of the value constraints, or a revision one references is not "
              + "available"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Either value constraint does not exist"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "A value constraint, a revision one references or the terminology server can not be reached"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response diffValueConstraint(
      @Parameter(description = "Identifier of the value constraint to compare: the after side.", required = true)
      @PathParam(PP_ID) String id,
      @Parameter(description = "The value constraint to compare against, the before side: its bare identifier or "
          + "its full IRI.", required = true)
      @QueryParam(QP_AGAINST) Optional<String> against,
      @Parameter(description = "A BCP-47 language tag, such as fr. Labels are compared, and reported, in that "
          + "language where the release holds one.")
      @QueryParam(QP_LANG) Optional<String> lang) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    CedarValueConstraintId after = readableValueConstraint(c, id);
    if (against.isEmpty() || against.get().isBlank()) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.MISSING_PARAMETER)
          .parameter("name", QP_AGAINST)
          .message("against must identify the value constraint to compare against")
          .build();
    }
    CedarValueConstraintId before = readableValueConstraint(c, against.get().trim());
    try {
      ObjectNode beforeRules = codedRules(c, before);
      ObjectNode afterRules = codedRules(c, after);
      return ValueConstraintEvaluation.evaluate(cedarConfig, "value-constraints/diff",
          ValueConstraintEvaluation.diffRequest(beforeRules, afterRules, lang.orElse(null)));
    } catch (SchemaBindingWrite.Refusal e) {
      return e.response;
    }
  }

  /** The value constraint a request names, once the caller is shown to have the read permission and capability. */
  private CedarValueConstraintId readableValueConstraint(CedarRequestContext c, String id) throws CedarException {
    CedarValueConstraintId vid = valueConstraintId(id);
    c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
    userMustHaveCapabilityOnArtifact(c, vid, ResourceCapability.READ_RESOURCE);
    return vid;
  }

  /**
   * The coded rules of a value constraint the caller may read, with every reference resolved as the exact published
   * revision it identifies.
   *
   * @throws SchemaBindingWrite.Refusal when the rules are not coded, do not resolve, or can not be read
   */
  private ObjectNode codedRules(CedarRequestContext c, CedarValueConstraintId vid) throws CedarException {
    ValueConstraintCommandSource.Answer answer;
    try {
      answer = valueConstraintAnswer(c, microserviceUrlUtil.getArtifact().getArtifactTypeWithId(VALUE_CONSTRAINT, vid));
    } catch (java.io.IOException unreachable) {
      throw ValueConstraintEvaluation.unreadable();
    }
    ObjectNode stored = ValueConstraintEvaluation.storedDefinition(answer, vid.getId());
    return ValueConstraintEvaluation.terminologyRules(stored, ValueConstraintEvaluation.dependencies(
        linkedDataUtil.getLinkedDataId(VALUE_CONSTRAINT, ""),
        (dependency, version) -> valueConstraintAnswer(c,
            ValueConstraintEvaluation.exactVersionUrl(microserviceUrlUtil, dependency, version))));
  }

  /**
   * The identity a request addresses, which must be one this deployment mints for value constraints. The
   * identity of another kind, another deployment or a malformed one is answered as not found, so this
   * route never reaches a document of another type.
   */
  private CedarValueConstraintId valueConstraintId(String id) throws CedarException {
    String resolved = linkedDataUtil.resolveResourceId(VALUE_CONSTRAINT, id);
    String collection = linkedDataUtil.getLinkedDataId(VALUE_CONSTRAINT, "");
    if (!resolved.startsWith(collection) || !UUID.matcher(resolved.substring(collection.length())).matches()) {
      throw new CedarObjectNotFoundException("No value constraint has this identifier")
          .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
          .parameter("id", id);
    }
    return CedarValueConstraintId.build(resolved);
  }

  @PATCH
  @Timed
  @Path("/{id}/publication")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Publish a value constraint", description = "Publish this draft at the requested version. "
      + "Requires the draft ETag in If-Match and authority to publish. Required terminology releases must resolve.",
      tags = {"Value Constraints", "Versioning"}, parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(required = true, content = @Content(schema = @Schema(implementation =
      org.metadatacenter.cedar.resource.resources.swaggermodel.PublishArtifactRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Published revision",
          content = @Content(schema = @Schema(ref = "#/components/schemas/PublishedValueConstraintRecord")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Invalid revision, version or release"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Authentication required"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Publication is disabled or forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such revision"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Revision conflict"),
      @ApiResponse(responseCode = "412", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Draft changed"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A required terminology release cannot be verified")
  })
  public Response publishArtifact(@PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    return operationResource(new CommandVersionResource(cedarConfig))
        .publishArtifact(ValueConstraintLifecycle.ROUTE_KIND, valueConstraintId(id).getId());
  }

  @PATCH
  @Timed
  @Path("/{id}/version")
  @Consumes(MediaType.APPLICATION_JSON)
  @Operation(summary = "Renumber a draft value constraint", description = "Change the semantic version ('pav:version') of the head draft of a value constraint series without publishing it. "
      + "Requires the draft ETag in If-Match and owner authority. Refuses published revisions, drafts with a successor, and versions not strictly greater than the published predecessor's version.",
      tags = {"Value Constraints", "Versioning"}, parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(required = true, content = @Content(schema = @Schema(implementation =
      org.metadatacenter.cedar.resource.resources.swaggermodel.RenumberDraftRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Renumbered draft revision",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactRecord")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Invalid version, version not above predecessor, or revision is published"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Authentication required"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Definition writes disabled or caller is not owner"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "No such revision"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Draft has a successor or lifecycle conflict"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response renumberDraft(@PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    return operationResource(new CommandVersionResource(cedarConfig))
        .renumberDraft(ValueConstraintLifecycle.ROUTE_KIND, valueConstraintId(id).getId());
  }

  private static Response writesDisabled(CedarErrorKey errorKey) {
    return CedarResponse.status(CedarResponseStatus.FORBIDDEN)
        .errorKey(errorKey)
        .errorReasonKey(org.metadatacenter.error.CedarErrorReasonKey.DEFINITION_WRITES_DISABLED)
        .message("Value-constraint definition writes are disabled on this deployment; nothing was written")
        .build();
  }
}
