package org.metadatacenter.cedar.resource.resources;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.cedar.resource.open.OpenFolderResponse;
import org.metadatacenter.cedar.util.dw.AnonymousAccess;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceResource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarDependencyUnavailableException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.request.NodeListRequest;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.util.NodeListUtil;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.http.PagedSortedTypedQuery;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.CedarQueryParameters.*;

/**
 * Resource owns every anonymous read decision, for artifacts and folder listings alike; OpenView
 * is only a compatibility adapter that relays these routes under its own URLs.
 */
@Path("/open")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Open artifacts")
@ApiResponses({
    @ApiResponse(responseCode = "401", description = "The artifact or folder is private, and so is every folder above it",
        content = @Content(schema = @Schema(implementation = CedarError.class))),
    @ApiResponse(responseCode = "404", description = "The artifact or folder does not exist",
        content = @Content(schema = @Schema(implementation = CedarError.class))),
    @ApiResponse(responseCode = "503", description = "A required backend is unavailable",
        content = @Content(schema = @Schema(implementation = CedarError.class)))
})
public class OpenArtifactsResource extends CedarMicroserviceResource {
  public OpenArtifactsResource(CedarConfig config) {
    super(config);
  }

  @GET @Timed @Path("/templates/{id}")
  @Operation(summary = "Read an open template anonymously", description = "User credentials never broaden access.")
  @ApiResponse(responseCode = "200", description = "The open artifact as JSON",
      content = @Content(schema = @Schema(implementation = org.metadatacenter.util.artifact.SchemaArtifactDocument.class)))
  public Response template(@PathParam(PP_ID) String id) throws CedarException {
    return readOpen(id, CedarResourceType.TEMPLATE);
  }

  @GET @Timed @Path("/template-elements/{id}")
  @Operation(summary = "Read an open element anonymously", description = "User credentials never broaden access.")
  @ApiResponse(responseCode = "200", description = "The open artifact as JSON",
      content = @Content(schema = @Schema(implementation = org.metadatacenter.util.artifact.SchemaArtifactDocument.class)))
  public Response element(@PathParam(PP_ID) String id) throws CedarException {
    return readOpen(id, CedarResourceType.ELEMENT);
  }

  @GET @Timed @Path("/template-fields/{id}")
  @Operation(summary = "Read an open field anonymously", description = "User credentials never broaden access.")
  @ApiResponse(responseCode = "200", description = "The open artifact as JSON",
      content = @Content(schema = @Schema(implementation = org.metadatacenter.util.artifact.SchemaArtifactDocument.class)))
  public Response field(@PathParam(PP_ID) String id) throws CedarException {
    return readOpen(id, CedarResourceType.FIELD);
  }

  @GET @Timed @Path("/value-constraints/{id}")
  @Operation(summary = "Read an open value constraint anonymously", description = "User credentials never broaden access.")
  @ApiResponse(responseCode = "200", description = "The open artifact as JSON",
      content = @Content(schema = @Schema(ref = "#/components/schemas/StoredValueConstraint")))
  public Response valueConstraint(@PathParam(PP_ID) String id) throws CedarException {
    return readOpen(id, CedarResourceType.VALUE_CONSTRAINT);
  }

  @GET @Timed @Path("/value-constraints/{id}/download")
  @Produces({MediaType.APPLICATION_JSON, ValueConstraintFhirExport.MEDIA_TYPE_FHIR_JSON})
  @Operation(summary = "Download an open value constraint anonymously", description = "User credentials never broaden access.")
  @ApiResponse(responseCode = "200", description = "The open artifact as JSON",
      content = @Content(schema = @Schema(ref = "#/components/schemas/StoredValueConstraint")))
  public Response downloadValueConstraint(@PathParam(PP_ID) String id) throws CedarException {
    Response result = valueConstraint(id);
    if (result.getStatus() != 200) return result;
    String resolved = linkedDataUtil.resolveResourceId(CedarResourceType.VALUE_CONSTRAINT, id);
    String stem = java.util.Objects.requireNonNull(linkedDataUtil.getUUID(resolved, CedarResourceType.VALUE_CONSTRAINT));
    var fhirFormat = ValueConstraintFhirExport.requestedFhirFormat(uriInfo.getQueryParameters());
    if (fhirFormat.isPresent()) {
      Boolean includePinExt = ValueConstraintFhirExport.parsePinExtensions(uriInfo.getQueryParameters());
      if (includePinExt == null) {
        return ValueConstraintEvaluation.invalidParameter(
            ValueConstraintFhirExport.QP_PIN_EXTENSIONS, "pin_extensions must be true or false");
      }
      Object entity = result.getEntity();
      com.fasterxml.jackson.databind.JsonNode parsed;
      try {
        if (entity instanceof com.fasterxml.jackson.databind.JsonNode jn) {
          parsed = jn;
        } else if (entity instanceof byte[] bytes) {
          parsed = org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER.readTree(bytes);
        } else if (entity instanceof String str) {
          parsed = org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER.readTree(str);
        } else if (entity instanceof java.io.InputStream is) {
          parsed = org.metadatacenter.util.json.JsonMapper.STRICT_MAPPER.readTree(is.readAllBytes());
        } else {
          return CedarResponse.internalServerError().errorKey(CedarErrorKey.INVALID_DATA)
              .message("Open value constraint body was not readable for FHIR export").build();
        }
      } catch (java.io.IOException e) {
        throw new org.metadatacenter.exception.CedarProcessingException(e);
      }
      if (!(parsed instanceof com.fasterxml.jackson.databind.node.ObjectNode storedJson)) {
        return CedarResponse.internalServerError().errorKey(CedarErrorKey.INVALID_DATA)
            .message("Stored open value constraint is not a JSON object").build();
      }
      return ValueConstraintFhirExport.exportStored(
          cedarConfig, null, null, storedJson, stem, fhirFormat.get(), includePinExt);
    }
    return Response.fromResponse(result).header("Content-Disposition", "attachment; filename=\""
        + stem + ".json\"").build();
  }

  @GET @Timed @Path("/value-constraints/{id}/expand")
  @AnonymousAccess
  @Operation(summary = "List the terms an open coded value constraint admits, anonymously",
      description = "Expand an open coded value constraint, whose datatype is iri, into one page of the terms it "
          + "admits. Openness is decided exactly as for reading the value constraint, before any parameter is read, "
          + "and user credentials never broaden it. Every reference the value constraint states, at any depth, is "
          + "resolved as the exact published revision it identifies, whether or not that revision is open. The "
          + "answer holds only terms, never the identity or metadata of a dependency. The terminology server "
          + "evaluates the rules from local terminology snapshots alone, and its answer is returned unchanged and "
          + "never cached.")
  @ApiResponse(responseCode = "200", description = "One page of the expansion, or why it is unavailable",
      content = @Content(schema = @Schema(implementation =
          org.metadatacenter.cedar.resource.resources.swaggermodel.ValueConstraintExpansionResponse.class)))
  @ApiResponse(responseCode = "400", description = "The value constraint is open, and it is not coded, a reference "
      + "it states does not resolve, limit, count or offset is not an integer, activeOnly is not true or false, limit "
      + "or count is outside 1 to 200, limit and count differ, offset is negative, or lang is malformed. A closed "
      + "value constraint answers 401 whatever its parameters.",
      content = @Content(schema = @Schema(implementation = CedarError.class)))
  @ApiResponse(responseCode = "403", description = "A revision the value constraint references is not available",
      content = @Content(schema = @Schema(implementation = CedarError.class)))
  public Response expandOpenValueConstraint(
      @Parameter(description = "Value constraint identifier: the bare identifier or the percent-encoded full IRI.",
          required = true)
      @PathParam(PP_ID) String id,
      @Parameter(description = "Keeps only the terms whose displayed label, IRI or code contains this text, "
          + "ignoring case.")
      @QueryParam(ValueConstraintEvaluation.QP_FILTER) Optional<String> filter,
      // The numbers and the flag are read as text and parsed only once openness is decided, so a malformed value
      // can not answer for a closed value constraint before its 401 does.
      @Parameter(description = "The most members to return, from 1 to 200. Defaults to 50.",
          schema = @Schema(type = "integer", minimum = "1", maximum = "200", defaultValue = "50"))
      @QueryParam(QP_LIMIT) Optional<String> limit,
      @Parameter(description = "Another name for limit, from 1 to 200. A request that sends both must give them "
          + "the same value.", schema = @Schema(type = "integer", minimum = "1", maximum = "200"))
      @QueryParam(ValueConstraintEvaluation.QP_COUNT) Optional<String> count,
      @Parameter(description = "How many members of the ordered expansion to skip. Defaults to 0.",
          schema = @Schema(type = "integer", minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<String> offset,
      @Parameter(description = "Leaves out every term its source marks obsolete. It only narrows what the value "
          + "constraint admits. Defaults to false.", schema = @Schema(type = "boolean", defaultValue = "false"))
      @QueryParam(ValueConstraintEvaluation.QP_ACTIVE_ONLY) Optional<String> activeOnly,
      @Parameter(description = "A BCP-47 language tag, such as fr. Each member displays its label in that language "
          + "when its release holds one.")
      @QueryParam(QP_LANG) Optional<String> lang) throws CedarException {
    CedarResourceType type = CedarResourceType.VALUE_CONSTRAINT;
    CedarArtifactId artifactId = openArtifactId(id, type);
    Response closed = notOpen(artifactId, type);
    if (closed != null) return noStore(closed);
    ValueConstraintEvaluation.ExpansionQuery query;
    try {
      query = ValueConstraintEvaluation.ExpansionQuery.parse(filter.orElse(null), limit.orElse(null),
          count.orElse(null), offset.orElse(null), activeOnly.orElse(null), lang.orElse(null));
    } catch (SchemaBindingWrite.Refusal malformed) {
      return noStore(malformed.response);
    }
    Response refusal = query.refusal();
    if (refusal != null) return noStore(refusal);

    // Only after openness is proved, and with the internal identity readOpen uses: never the HTTP caller's credential.
    CedarRequestContext service = CedarRequestContextFactory.fromAdminUser(cedarConfig, dataServices.getNeoUserService());
    CedarValueConstraintId vid = CedarValueConstraintId.build(artifactId.getId());
    try {
      ValueConstraintCommandSource.Answer answer;
      try {
        answer = ValueConstraintEvaluation.read(cedarConfig, service,
            microserviceUrlUtil.getArtifact().getArtifactTypeWithId(type, artifactId));
      } catch (IOException e) {
        throw ValueConstraintEvaluation.unreadable();
      }
      if (answer.status() == 404 || answer.status() == 403) return noStore(CedarResponse.notFound().id(artifactId).build());
      ObjectNode stored = ValueConstraintEvaluation.storedDefinition(answer, vid.getId());
      ObjectNode rules = ValueConstraintEvaluation.terminologyRules(stored, ValueConstraintEvaluation.dependencies(
          linkedDataUtil.getLinkedDataId(type, ""),
          (dependency, version) -> ValueConstraintEvaluation.read(cedarConfig, service,
              ValueConstraintEvaluation.exactVersionUrl(microserviceUrlUtil, dependency, version))));
      return ValueConstraintEvaluation.evaluate(cedarConfig, "value-constraints/expand", query.request(rules));
    } catch (SchemaBindingWrite.Refusal e) {
      return noStore(e.response);
    }
  }

  /** The answer, marked so that no cache keeps it: openness can be revoked at any moment. */
  private static Response noStore(Response answer) {
    return Response.fromResponse(answer).header("Cache-Control", ValueConstraintEvaluation.NO_STORE).build();
  }

  @GET @Timed @Path("/template-instances/{id}")
  @Operation(summary = "Read an open instance anonymously", description = "User credentials never broaden access.")
  @ApiResponse(responseCode = "200", description = "The open artifact as JSON",
      content = @Content(schema = @Schema(implementation = org.metadatacenter.util.artifact.InstanceArtifactDocument.class)))
  public Response instance(@PathParam(PP_ID) String id) throws CedarException {
    return readOpen(id, CedarResourceType.INSTANCE);
  }

  @GET @Timed @Path("/folders/{id}")
  @AnonymousAccess
  @Operation(summary = "List the contents of an open folder anonymously",
      description = "Return a caller-independent public projection of what an open folder holds. A folder is "
          + "listed when it is open itself or when a folder above it is, and opening a folder makes its whole "
          + "subtree readable here. The answer states the folder's own name and description. The breadcrumb "
          + "starts at the highest open folder and carries each folder's identifier and name. Private folders above "
          + "it are left out. A child summary carries its identifier, type and name, and for a field, element, template or value constraint also its version and publication "
          + "status. No ACL, provenance, timestamp, DOI or caller-specific permission is returned. User "
          + "credentials never broaden access. Openness is checked before any parameter, so a private folder "
          + "answers 401 whatever the request asks for.")
  @ApiResponse(responseCode = "200", description = "One page of the folder's contents, and its path",
      content = @Content(schema = @Schema(ref = "#/components/schemas/OpenFolderResponse")))
  @ApiResponse(responseCode = "400", description = "A paging, sort or filter parameter is not valid",
      content = @Content(schema = @Schema(implementation = CedarError.class)))
  public Response folder(
      @Parameter(description = "Folder identifier: the bare identifier or the percent-encoded full IRI.",
          required = true)
      @PathParam(PP_ID) String id,
      @Parameter(description = "Comma-separated resource types to include, in place of all of them: "
          + "'folder', 'field', 'element', 'template', 'instance', 'value-constraint'.")
      @QueryParam(QP_RESOURCE_TYPES) Optional<String> resourceTypes,
      @Parameter(description = "Which versions of fields, elements, templates and value constraints to include: 'latest', "
          + "'latest-by-status' or 'all'.",
          schema = @Schema(type = "string", allowableValues = {"latest", "latest-by-status", "all"}))
      @QueryParam(QP_VERSION) Optional<String> versionParam,
      @Parameter(description = "Publication status of fields, elements, templates and value constraints to include: "
          + "'bibo:draft', 'bibo:published' or 'all'.",
          schema = @Schema(type = "string", allowableValues = {"bibo:draft", "bibo:published", "all"}))
      @QueryParam(QP_PUBLICATION_STATUS) Optional<String> publicationStatusParam,
      @Parameter(description = "Comma-separated sort fields; a leading '-' reverses one.")
      @QueryParam(QP_SORT) Optional<String> sortParam,
      @Parameter(description = "How many entries to return, from 1 to 500. Defaults to 100.",
          schema = @Schema(type = "integer", minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
      @Parameter(description = "How many entries to skip. Defaults to 0.",
          schema = @Schema(type = "integer", minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offsetParam) throws CedarException {
    CedarRequestContext anonymous = buildAnonymousRequestContext();
    String resolved = linkedDataUtil.resolveResourceId(CedarResourceType.FOLDER,
        id.contains("/") ? id : linkedDataUtil.getLinkedDataId(CedarResourceType.FOLDER, id));
    CedarFolderId folderId = CedarFolderId.build(resolved);
    FolderServiceSession folders = dataServices.getFolderServiceSession(anonymous);

    FolderServerFolder folder = folders.findFolderById(folderId);
    if (folder == null) {
      return CedarResponse.notFound()
          .id(folderId)
          .errorKey(CedarErrorKey.FOLDER_NOT_FOUND)
          .message("The folder can not be found")
          .build();
    }
    List<FolderServerResourceExtract> pathInfo = folders.findNodePathExtract(folder);
    boolean hasOpenAncestor = pathInfo.stream().anyMatch(segment -> Boolean.TRUE.equals(segment.getIsOpen()));
    if (!folder.isOpen() && !hasOpenAncestor) {
      return CedarResponse.unauthorized().id(folderId).build();
    }

    PagedSortedTypedQuery query = new PagedSortedTypedQuery(cedarConfig.getResourceRESTAPI().getPagination())
        .resourceTypes(resourceTypes)
        .version(versionParam)
        .publicationStatus(publicationStatusParam)
        .sort(sortParam)
        .limit(limitParam)
        .offset(offsetParam);
    query.queryParameters(uriInfo.getQueryParameters());
    query.validate();

    URI absoluteURI = uriInfo.getAbsolutePathBuilder()
        .queryParam(QP_RESOURCE_TYPES, query.getResourceTypesAsString())
        .queryParam(QP_VERSION, query.getVersionAsString())
        .queryParam(QP_PUBLICATION_STATUS, query.getPublicationStatusAsString())
        .queryParam(QP_SORT, query.getSortListAsString())
        .build();

    NodeListRequest request = NodeListUtil.buildNodeListRequest(query);
    List<FolderServerResourceExtract> resources = folders.findFolderContentsExtract(folderId, request);
    long total = folders.findFolderContentsCount(folderId, request);
    OpenFolderResponse body = new OpenFolderResponse(folder, request, total,
        LinkHeaderUtil.getPagingLinkHeaders(absoluteURI.toString(), total, request.getLimit(), request.getOffset()),
        resources, pathInfo);
    // Openness can be revoked at any moment, so a listing is never served from a cache.
    return Response.ok().entity(body).header("Cache-Control", "no-store").build();
  }

  @AnonymousAccess
  private Response readOpen(String id, CedarResourceType type) throws CedarException {
    CedarArtifactId artifactId = openArtifactId(id, type);
    Response closed = notOpen(artifactId, type);
    if (closed != null) return closed;

    // Only after openness is proved: artifact still requires both the internal service key and a
    // backend user identity. Never substitute the HTTP caller's credential on this anonymous path.
    String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(type, artifactId);
    try (ClassicHttpResponse upstream = new ArtifactServiceClient(cedarConfig).get(url,
        CedarRequestContextFactory.fromAdminUser(cedarConfig, dataServices.getNeoUserService()))) {
      Response.ResponseBuilder result = Response.status(upstream.getCode()).type(MediaType.APPLICATION_JSON);
      if (upstream.getEntity() != null) result.entity(EntityUtils.toByteArray(upstream.getEntity()));
      // Openness can be revoked independently of the document revision; do not serve cached bodies.
      return result.header("Cache-Control", "no-store").build();
    } catch (IOException e) {
      throw new CedarDependencyUnavailableException("Downstream service is unavailable", e);
    }
  }

  /** The identity of the artifact of this type that a request names by its bare identifier or full IRI. */
  private CedarArtifactId openArtifactId(String id, CedarResourceType type) {
    String resolved = linkedDataUtil.resolveResourceId(type, id.contains("/") ? id : linkedDataUtil.getLinkedDataId(type, id));
    // Every caller passes an artifact type.
    CedarArtifactId artifactId = CedarArtifactId.build(resolved, type);
    if (artifactId == null) {
      throw new IllegalStateException("The type " + type + " is not an artifact type");
    }
    return artifactId;
  }

  /**
   * The refusal of an artifact that does not exist, 404, or that is neither open nor inside an open folder, 401, or
   * null when anyone may read it. The decision is made anonymously, so user credentials never broaden it.
   */
  @AnonymousAccess
  private @Nullable Response notOpen(CedarArtifactId artifactId, CedarResourceType type) {
    FolderServiceSession folders = dataServices.getFolderServiceSession(buildAnonymousRequestContext());
    FolderServerArtifact artifact = folders.findArtifactById(artifactId);
    if (artifact == null || artifact.getType() != type) return CedarResponse.notFound().id(artifactId).build();
    if (!artifact.isOpen() && !folders.isArtifactOpenImplicitly(artifactId)) {
      return CedarResponse.unauthorized().id(artifactId).build();
    }
    return null;
  }
}
