package org.metadatacenter.cedar.resource.resources;

import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.CedarPathParameters.PP_KIND;

import org.metadatacenter.server.ArtifactGraphUpdateResult;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.validation.IdentifierPolicy;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.rest.assertion.noun.CedarParameter;
import org.metadatacenter.rest.assertion.noun.CedarRequestBody;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.ProxyUtil;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.ModelUtil;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import static org.metadatacenter.rest.assertion.GenericAssertions.NonEmpty;
import org.jspecify.annotations.Nullable;

@Path("/")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Command")
@SecurityRequirement(name = "api_key")
public class CommandAnnotationsResource extends AbstractResourceServerResource {

  public CommandAnnotationsResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @Consumes(MediaType.APPLICATION_JSON)
  public Response setDOI(@PathParam(PP_KIND) String kind, @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    CedarResourceType expectedType = switch (kind) {
      case "templates" -> CedarResourceType.TEMPLATE;
      case "template-elements" -> CedarResourceType.ELEMENT;
      case "template-fields" -> CedarResourceType.FIELD;
      default -> CedarResourceType.INSTANCE;
    };
    id = linkedDataUtil.resolveResourceId(expectedType, id);

    CedarRequestBody requestBody = c.request().getRequestBody().mustHaveOnly("doi");
    c.must(requestBody).be(NonEmpty);
    CedarParameter doiParameter = requestBody.get("doi");
    c.must(doiParameter).be(NonEmpty);

    String requested = presentValue(doiParameter);
    String doiInRequest = requested.matches("10\\.[0-9]+/.+") ? "https://doi.org/" + requested : requested;
    CedarUntypedArtifactId artifactId = CedarUntypedArtifactId.build(id);
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);

    userMustHaveCapabilityOnArtifact(c, artifactId, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.UPDATE_RESOURCE);

    FolderServerArtifact folderServerOldResource = folderSession.findArtifactById(artifactId);

    CedarResourceType resourceType = folderServerOldResource.getType();

    if (resourceType != expectedType) return CedarResponse.notFound().build();
    if (!resourceType.supportsDOI()) {
      return CedarResponse.badRequest()
          .message("The doi is not supported by the given resource type")
          .errorKey(CedarErrorKey.DOI_NOT_SUPPORTED_BY_RESOURCE_TYPE)
          .parameter("resourceType", resourceType)
          .build();
    }

    String ifMatch = c.getIfMatchHeader();
    if (RevisionPreconditionParser.isAbsent(ifMatch)) {
      return CedarResponse.preconditionRequired()
          .id(artifactId.getId())
          .errorKey(CedarErrorKey.ARTIFACT_PRECONDITION_REQUIRED)
          .message("Updating artifact annotations requires its current ETag in If-Match")
          .build();
    }

    String existingDOI = folderServerOldResource.getDOI();
    if (existingDOI != null) {
      if (!existingDOI.equals(doiInRequest)) {
        return CedarResponse.badRequest()
            .message("The doi can not be altered")
            .errorKey(CedarErrorKey.DOI_CAN_NOT_BE_ALTERED)
            .parameter("existingDOI", existingDOI)
            .parameter("doi", doiInRequest)
            .build();
      }
    }

    String artifactGetUrl = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, artifactId.getId(), Optional.empty());
    ClassicHttpResponse artifactGetResponse = new ArtifactServiceClient(cedarConfig).get(artifactGetUrl, c);
    if (Response.Status.Family.familyOf(artifactGetResponse.getCode()) != Response.Status.Family.SUCCESSFUL) {
      return generateStatusResponse(artifactGetResponse);
    }
    Header revisionHeader = artifactGetResponse.getFirstHeader(jakarta.ws.rs.core.HttpHeaders.ETAG);
    String expectedEtag = revisionHeader == null ? null : revisionHeader.getValue();
    if (expectedEtag != null && !expectedEtag.isBlank() && !etagMatches(ifMatch, expectedEtag)) {
      return CedarResponse.status(org.metadatacenter.http.CedarResponseStatus.PRECONDITION_FAILED)
          .id(artifactId.getId())
          .errorKey(CedarErrorKey.ARTIFACT_HAS_MOVED_ON)
          .parameter("currentETag", expectedEtag)
          .message("The artifact has changed since it was read")
          .build();
    }
    JsonNode oldArtifactContent;
    try {
      oldArtifactContent = JsonMapper.STRICT_MAPPER.readTree(
          EntityUtils.toString(artifactGetResponse.getEntity(), StandardCharsets.UTF_8));
    } catch (IOException | ParseException e) {
      throw new CedarProcessingException(e);
    }
    String artifactDOI = ModelUtil.extractDOIFromResource(oldArtifactContent).getValue();
    if (artifactDOI != null && !artifactDOI.equals(doiInRequest)) {
      return doiCanNotBeAltered(artifactDOI, doiInRequest);
    }

    Map<NodeProperty, String> updateFields = new HashMap<>();
    updateFields.put(NodeProperty.DOI, doiInRequest);

    // A prior request may have committed the document but not its graph projection or its index
    // document. Repeating the same DOI repairs both without replacing the document or incrementing
    // its revision.
    if (artifactDOI != null) {
      if (existingDOI != null) {
        updateIndexResource(folderServerOldResource, c);
        return withOptionalEtag(Response.ok().entity(folderServerOldResource), expectedEtag);
      }
      FolderServerArtifact repaired = folderSession.updateArtifactById(artifactId, resourceType, updateFields);
      if (repaired == null) {
        return CedarResponse.internalServerError().build();
      }
      updateIndexResource(repaired, c);
      return withOptionalEtag(Response.ok().entity(repaired), expectedEtag);
    }

    String oldArtifactContentJson = oldArtifactContent.toString();
    if (!IdentifierPolicy.isValid(doiInRequest)) {
      return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_INPUT)
          .message("The DOI must resolve to an absolute IRI").build();
    }
    ObjectNode objectNode = ModelUtil.withDOI(oldArtifactContent, resourceType, doiInRequest);
    if (objectNode == null) {
      return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_INPUT)
          .message("Cannot attach the DOI to the stored @context or _annotations").build();
    }

    boolean artifactUpdated = false;
    boolean graphUpdated = false;
    boolean supersededWrite = false;
    String replacementEtag = null;
    org.metadatacenter.cedar.resource.restore.ArtifactRestoreJob restoreJob = null;
    ArtifactPreImage artifactPreImage = new ArtifactPreImage(oldArtifactContentJson, expectedEtag);
    try {
      var artifactPutResponse = new ArtifactServiceClient(cedarConfig).put(artifactGetUrl, c,
          JsonMapper.STRICT_MAPPER.writeValueAsString(objectNode), expectedEtag);
      ProxyUtil.proxyResponseHeaders(artifactPutResponse, response);
      if (Response.Status.Family.familyOf(artifactPutResponse.getCode()) != Response.Status.Family.SUCCESSFUL) {
        return generateStatusResponse(artifactPutResponse);
      }
      artifactUpdated = true;
      replacementEtag = headerValue(artifactPutResponse, jakarta.ws.rs.core.HttpHeaders.ETAG);
      // Recorded before the graph update, for the same reason as on the artifact update path: in
      // the window between the two writes, the thing that would compensate is what dies.
      restoreJob = artifactRestoreCompletionService == null ? null
          : artifactRestoreCompletionService().prepare(artifactId, resourceType, artifactPreImage.content(),
              replacementEtag, false);

      FolderServerArtifact updatedResource;
      var stamped = stampedModificationProvenance(storedDocument(artifactPutResponse));
      if (restoreJob == null) {
        updatedResource = folderSession.updateArtifactById(artifactId, resourceType, updateFields,
            null, objectNode.toString(), stamped).resource();
      } else {
        var result = folderSession.updateArtifactById(artifactId, resourceType, updateFields, restoreJob.jobId(),
            objectNode.toString(), stamped);
        if (result.outcome() == ArtifactGraphUpdateResult.Outcome.SUPERSEDED) {
          supersededWrite = true;
          folderServerOldResource.setDOI(doiInRequest);
          return withOptionalEtag(Response.ok().entity(folderServerOldResource), replacementEtag);
        }
        updatedResource = result.resource();
      }
      if (updatedResource == null) {
        return CedarResponse.internalServerError().build();
      }
      graphUpdated = true;
      // The graph write moved the last-updated date and modifier, which search shows, sorts and
      // filters on.
      completeArtifactProjection(artifactId, c);
      return withOptionalEtag(Response.ok().entity(updatedResource), replacementEtag);
    } catch (JsonProcessingException e) {
      throw new CedarProcessingException(e);
    } finally {
      if (artifactUpdated && !graphUpdated && !supersededWrite && restoreJob != null) {
        artifactRestoreCompletionService().restoreNow(restoreJob, c);
      } else if (artifactUpdated && !graphUpdated && !supersededWrite) {
        restoreArtifactAfterFailedGraphUpdate(c, resourceType, artifactId, artifactPreImage, replacementEtag, false);
      }
      if (restoreJob != null && !graphUpdated) artifactRestoreCompletionService().forgetOutcome(restoreJob);
    }
  }

  private static Response withOptionalEtag(Response.ResponseBuilder builder, @Nullable String etag) {
    if (etag != null && !etag.isBlank()) {
      builder.header(jakarta.ws.rs.core.HttpHeaders.ETAG, etag);
    }
    return builder.build();
  }

  private Response doiCanNotBeAltered(String existingDOI, String requestedDOI) {
    return CedarResponse.badRequest()
        .message("The doi can not be altered")
        .errorKey(CedarErrorKey.DOI_CAN_NOT_BE_ALTERED)
        .parameter("existingDOI", existingDOI)
        .parameter("doi", requestedDOI)
        .build();
  }


}
