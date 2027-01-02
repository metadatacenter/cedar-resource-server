package org.metadatacenter.cedar.resource.resources;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import static org.metadatacenter.model.ModelNodeNames.*;
import jakarta.ws.rs.POST;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.cedar.deltafinder.TemplateUpdateComparison;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;
import org.metadatacenter.server.VersionedResourcePermissions;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.SiblingNameConflictException;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.exception.CedarObjectNotFoundException;
import org.metadatacenter.exception.CedarException;
import org.neo4j.driver.exceptions.ClientException;
import org.metadatacenter.exception.CedarBackendException;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.http.NameLength;
import io.swagger.v3.oas.annotations.media.Content;
import java.util.Locale;

import org.metadatacenter.server.ArtifactGraphUpdateResult;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.bridge.GraphDbPermissionReader;
import org.metadatacenter.cedar.resource.artifact.ArtifactServerRefusal;
import org.metadatacenter.cedar.resource.artifact.ArtifactServerUtil;
import org.metadatacenter.cedar.resource.deletion.ArtifactDeletionCompletionService;
import org.metadatacenter.cedar.resource.restore.ArtifactRestoreCompletionService;
import org.metadatacenter.cedar.resource.restore.ArtifactRestoreJob;
import org.metadatacenter.cedar.resource.restore.RestoreOutcome;
import org.metadatacenter.cedar.resource.deletion.ArtifactDeletionJob;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceResource;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.exception.*;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.id.*;
import org.metadatacenter.model.*;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerArtifactCurrentUserReport;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerCategoryCurrentUserReport;
import org.metadatacenter.model.folderserver.extract.FolderServerArtifactExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.report.FolderServerArtifactReport;
import org.metadatacenter.model.request.NodeListQueryType;
import org.metadatacenter.operation.CedarOperations;
import org.metadatacenter.proxy.ArtifactProxy;
import org.metadatacenter.rest.assertion.noun.CedarInPlaceParameter;
import org.metadatacenter.rest.assertion.noun.CedarParameter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.*;
import org.metadatacenter.server.cache.user.ProvenanceNameUtil;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
import org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService;
import org.metadatacenter.server.search.permission.SearchPermissionEnqueueService;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.permission.category.CategoryCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.util.CedarResourceTypeUtil;
import org.metadatacenter.util.JsonPointerValuePair;
import org.metadatacenter.util.ModelUtil;
import org.metadatacenter.util.TrustedByUtil;
import org.metadatacenter.util.artifact.ArtifactReportUtil;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.CedarUrlUtil;
import org.metadatacenter.util.http.ProxyUtil;
import org.metadatacenter.util.http.ArtifactRequestNotSentException;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.metadatacenter.constant.CedarQueryParameters.QP_FOLDER_ID;
import static org.metadatacenter.constant.CedarQueryParameters.QP_VERBATIM;
import static org.metadatacenter.model.ModelNodeNames.SCHEMA_ORG_DESCRIPTION;
import static org.metadatacenter.model.ModelNodeNames.SCHEMA_ORG_NAME;
import static org.metadatacenter.rest.assertion.GenericAssertions.NonEmpty;
import org.jspecify.annotations.Nullable;

public abstract class AbstractResourceServerResource extends CedarMicroserviceResource {

  @jakarta.ws.rs.core.Context
  private jakarta.ws.rs.container.ResourceContext resourceContext;

  /** Initializes request-scoped context on a shared operation implementation. */
  protected <T> T operationResource(T operation) {
    return resourceContext.initResource(operation);
  }


  private static final Logger log = LoggerFactory.getLogger(AbstractResourceServerResource.class);

  protected static @Nullable NodeIndexingService nodeIndexingService;
  protected static @Nullable NodeSearchingService nodeSearchingService;
  protected static @Nullable SearchPermissionEnqueueService searchPermissionEnqueueService;
  protected static @Nullable ArtifactDeletionCompletionService artifactDeletionCompletionService;
  protected static @Nullable ArtifactRestoreCompletionService artifactRestoreCompletionService;
  protected static org.metadatacenter.server.resource.@Nullable ArtifactCreateCleanupService artifactCreateCleanupService;

  public static void injectArtifactCreateCleanupService(org.metadatacenter.server.resource.ArtifactCreateCleanupService service) {
    artifactCreateCleanupService = service;
  }
  protected static org.metadatacenter.cedar.resource.version.@Nullable VersionProjectionService versionProjectionService;

  public static void injectVersionProjectionService(org.metadatacenter.cedar.resource.version.VersionProjectionService service) {
    versionProjectionService = service;
  }

  protected java.util.List<String> relatedVersionIds(String id) {
    try {
      return versionProjectionService == null ? java.util.List.of() : versionProjectionService.relatedIds(id);
    } catch (Exception failure) {
      log.warn("Version projections for {} remain recorded for the relay", id, failure);
      return java.util.List.of();
    }
  }

  protected void completeVersionProjections(CedarRequestContext context, java.util.Collection<String> ids) {
    if (versionProjectionService != null) versionProjectionService.completeRelated(ids,nodeIndexingService(),context);
  }


  /** Refuses a folder name that holds a character no folder name may hold, and says which character it is. */
  protected Response invalidFolderNameResponse(CedarErrorKey errorKey, String name, String refusedCharacter) {
    return CedarResponse.badRequest()
        .errorKey(errorKey)
        .message(refusedCharacter.equals("/")
            ? "A folder name can not contain \"/\""
            : "A folder name can not contain a control character")
        .parameter("name", name)
        .parameter("refusedCharacter", refusedCharacter)
        .build();
  }

  private static boolean nameIsTaken(FolderServiceSession folderSession, FolderServerFolder folder, String name) {
    List<FolderServerFolder> path = folderSession.findFolderPath(folder);
    if (path == null || path.size() < 2) return false;
    CedarFolderId parentId = path.get(path.size() - 2).getResourceId();
    return folderSession.findFilesystemResourceByParentFolderIdAndName(parentId, name) != null;
  }

  protected Response siblingNameConflictResponse(@Nullable String name) {
    return CedarResponse.conflict()
        .errorKey(CedarErrorKey.UNIQUE_CONSTRAINT_COLLISION)
        .message("A sibling with the same name already exists")
        .parameter("name", name)
        .build();
  }


  public AbstractResourceServerResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  public AbstractResourceServerResource(CedarConfig cedarConfig, CedarDataServices dataServices) {
    super(cedarConfig, dataServices);
  }


  // Each service is injected once at startup, before any request. A resource used without it fails here.
  protected static NodeIndexingService nodeIndexingService() {
    NodeIndexingService service = nodeIndexingService;
    if (service == null)
      throw new IllegalStateException("The resource server's nodeIndexingService was not injected");
    return service;
  }

  protected static NodeSearchingService nodeSearchingService() {
    NodeSearchingService service = nodeSearchingService;
    if (service == null)
      throw new IllegalStateException("The resource server's nodeSearchingService was not injected");
    return service;
  }

  protected static SearchPermissionEnqueueService searchPermissionEnqueueService() {
    SearchPermissionEnqueueService service = searchPermissionEnqueueService;
    if (service == null)
      throw new IllegalStateException("The resource server's searchPermissionEnqueueService was not injected");
    return service;
  }

  protected static ArtifactDeletionCompletionService artifactDeletionCompletionService() {
    ArtifactDeletionCompletionService service = artifactDeletionCompletionService;
    if (service == null)
      throw new IllegalStateException("The resource server's artifactDeletionCompletionService was not injected");
    return service;
  }

  protected static ArtifactRestoreCompletionService artifactRestoreCompletionService() {
    ArtifactRestoreCompletionService service = artifactRestoreCompletionService;
    if (service == null)
      throw new IllegalStateException("The resource server's artifactRestoreCompletionService was not injected");
    return service;
  }

  protected static org.metadatacenter.server.resource.ArtifactCreateCleanupService artifactCreateCleanupService() {
    org.metadatacenter.server.resource.ArtifactCreateCleanupService service = artifactCreateCleanupService;
    if (service == null)
      throw new IllegalStateException("The resource server's artifactCreateCleanupService was not injected");
    return service;
  }

  public static void injectServices(NodeIndexingService nodeIndexingService,
                                    NodeSearchingService nodeSearchingService,
                                    SearchPermissionEnqueueService searchPermissionEnqueueService) {
    AbstractResourceServerResource.nodeIndexingService = nodeIndexingService;
    AbstractResourceServerResource.nodeSearchingService = nodeSearchingService;
    AbstractResourceServerResource.searchPermissionEnqueueService = searchPermissionEnqueueService;
  }

  public static void injectArtifactRestoreCompletionService(
      ArtifactRestoreCompletionService restoreCompletionService) {
    artifactRestoreCompletionService = restoreCompletionService;
  }

  public static void injectArtifactDeletionCompletionService(
      ArtifactDeletionCompletionService deletionCompletionService) {
    AbstractResourceServerResource.artifactDeletionCompletionService = deletionCompletionService;
  }

  protected static <T extends FileSystemResource> T deserializeResource(ClassicHttpResponse proxyResponse, Class<T> klazz) throws CedarProcessingException {
    T resource = null;
    try {
      String responseString = EntityUtils.toString(proxyResponse.getEntity(), StandardCharsets.UTF_8);
      resource = JsonMapper.TOLERANT_MAPPER.readValue(responseString, klazz);
    } catch (IOException | ParseException e) {
      throw new CedarProcessingException(e);
    }
    return resource;
  }

  protected static void updateNameInObject(JsonNode jsonNode, @Nullable String name) {
    ((ObjectNode) jsonNode).put(ModelNodeNames.SCHEMA_ORG_NAME, name);
  }

  protected static void updateDescriptionInObject(JsonNode jsonNode, @Nullable String description) {
    if (description == null) {
      ((ObjectNode) jsonNode).remove(ModelNodeNames.SCHEMA_ORG_DESCRIPTION);
    } else {
      ((ObjectNode) jsonNode).put(ModelNodeNames.SCHEMA_ORG_DESCRIPTION, description);
    }
  }

  /** The value of a parameter that an assertion has already required to be present and non-empty. */
  protected static String presentValue(CedarParameter parameter) {
    String value = parameter.stringValue();
    if (value == null) {
      throw new IllegalStateException("The parameter " + parameter.getName() + " has no value");
    }
    return value;
  }

  /** The identifier of a resource whose type has been checked to be an artifact type. */
  protected static CedarArtifactId artifactId(String id, CedarResourceType resourceType) {
    CedarArtifactId artifactId = CedarArtifactId.build(id, resourceType);
    if (artifactId == null) {
      throw new IllegalStateException("The resource " + id + " has the type " + resourceType
          + ", which is not an artifact type");
    }
    return artifactId;
  }

  /** The identifier of a resource whose type has been checked to be a folder or an artifact type. */
  protected static CedarFilesystemResourceId filesystemResourceId(String id, CedarResourceType resourceType) {
    CedarFilesystemResourceId resourceId = CedarFilesystemResourceId.build(id, resourceType);
    if (resourceId == null) {
      throw new IllegalStateException("The resource " + id + " has the type " + resourceType
          + ", which is neither a folder nor an artifact type");
    }
    return resourceId;
  }

  /** The payload of a backend call that has already been checked not to be an error. */
  protected static <T> T payloadOf(BackendCallResult<T> result) {
    T payload = result.getPayload();
    if (payload == null) {
      throw new IllegalStateException("A successful backend call returned no result");
    }
    return payload;
  }

  /**
   * Creates a document on the artifact server for a command, at the identity its caller chose when there
   * is one, and records the outcome against the command's cleanup job.
   */
  protected Response executeResourceCreateOnArtifactServer(CedarRequestContext context, CedarResourceType resourceType,
                                                           Optional<CedarArtifactId> identity, String content,
                                                           String cleanupJob) throws CedarProcessingException {
    return executeResourceCreateOnArtifactServer(context, resourceType, identity, content, cleanupJob, null);
  }

  /**
   * As above. A value-constraint copy or successor passes {@code transition}, and is then created with the
   * resource server's own transition parameter, by POST or at the caller's chosen identity by PUT; see
   * {@link #sendCreateToArtifactServer(CedarRequestContext, CedarResourceType, Optional, String, String,
   * ArtifactServerUtil.ValueConstraintTransition)}.
   */
  protected Response executeResourceCreateOnArtifactServer(CedarRequestContext context, CedarResourceType resourceType,
                                                           Optional<CedarArtifactId> identity, String content,
                                                           String cleanupJob,
                                                           ArtifactServerUtil.@Nullable ValueConstraintTransition transition)
      throws CedarProcessingException {
    try {
      ClassicHttpResponse templateProxyResponse =
          sendCreateToArtifactServer(context, resourceType, identity, content, cleanupJob, transition);
      if (templateProxyResponse.getCode() == HttpStatus.SC_CREATED && templateProxyResponse.getEntity() != null) {
        String body = EntityUtils.toString(templateProxyResponse.getEntity(), StandardCharsets.UTF_8);
        templateProxyResponse.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity(body,
            org.apache.hc.core5.http.ContentType.APPLICATION_JSON));
        artifactCreateCleanupService().created(cleanupJob,
            JsonMapper.STRICT_MAPPER.readTree(body).path("@id").asText(), headerValue(templateProxyResponse, HttpHeaders.ETAG));
      } else artifactCreateCleanupService().rejected(cleanupJob, templateProxyResponse.getCode());
      ProxyUtil.proxyResponseHeaders(templateProxyResponse, response);

      int statusCode = templateProxyResponse.getCode();
      if (statusCode != HttpStatus.SC_CREATED) {
        // artifact was not created
        return generateStatusResponse(templateProxyResponse);
      } else {
        HttpEntity entity = templateProxyResponse.getEntity();
        String mediaType = entity.getContentType();
        URI locationURI = CedarUrlUtil.getLocationURI(templateProxyResponse);
        Response.ResponseBuilder created = locationURI == null ? Response.status(Response.Status.CREATED)
            : Response.created(locationURI);
        return created.type(mediaType)
            .header(HttpHeaders.ETAG, headerValue(templateProxyResponse, HttpHeaders.ETAG))
            .entity(entity.getContent()).build();
      }
    } catch (CedarProcessingException e) {
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * Sends a document to the artifact server to be created: by POST, which mints its identifier, or by PUT
   * at the identity a caller chose. The PUT carries no If-Match, since it asserts that nothing is stored
   * there yet, and the artifact server refuses it if something is.
   *
   * <p>The answer to a PUT can be lost after the document was stored. Its identity is known, so it is
   * read back, and a document found there is recorded against the create's cleanup job. The cleanup then
   * removes it unless the graph registers it, as it does after any registration that did not happen. The
   * PUT can also be stored after the read found nothing. The cleanup job has held the identity since
   * before the write, so its relay reads the identity again until no write can still land there, and
   * removes a document it finds unless the graph registers it. A POST whose answer is lost leaves
   * nothing to read back by, as before. A create the artifact server never received stored nothing, so
   * its cleanup job is dropped.
   */
  protected ClassicHttpResponse sendCreateToArtifactServer(CedarRequestContext context, CedarResourceType resourceType,
                                                           Optional<CedarArtifactId> identity, String content,
                                                           String cleanupJob) throws CedarProcessingException {
    return sendCreateToArtifactServer(context, resourceType, identity, content, cleanupJob, null);
  }

  /**
   * As above. A value-constraint copy or successor passes its {@code transition}: a POST when the artifact server
   * mints the identity, or a PUT without If-Match at the identity the caller chose, which is read back when its
   * answer is lost. The parameter is the resource server's constant, never a value from the caller's request.
   */
  protected ClassicHttpResponse sendCreateToArtifactServer(CedarRequestContext context, CedarResourceType resourceType,
                                                           Optional<CedarArtifactId> identity, String content,
                                                           String cleanupJob,
                                                           ArtifactServerUtil.@Nullable ValueConstraintTransition transition)
      throws CedarProcessingException {
    if (transition != null && (resourceType != CedarResourceType.VALUE_CONSTRAINT
        || (transition != ArtifactServerUtil.ValueConstraintTransition.COPY
        && transition != ArtifactServerUtil.ValueConstraintTransition.SUCCESSOR))) {
      throw new IllegalArgumentException("Only a value-constraint copy or successor can use a create transition");
    }
    ArtifactServiceClient client = new ArtifactServiceClient(cedarConfig);
    try {
      if (identity.isEmpty()) {
        String url = microserviceUrlUtil.getArtifact().getResourceType(resourceType);
        if (transition != null) {
          url = ArtifactServerUtil.withValueConstraintTransition(url, transition);
        }
        return client.post(bindingTarget(url, resourceType, content), context, content);
      }
      return putCreate(client, context, resourceType, identity.get(), content, cleanupJob, transition);
    } catch (ArtifactRequestNotSentException notSent) {
      artifactCreateCleanupService().notSent(cleanupJob);
      throw notSent;
    }
  }

  /** A create at the identity its caller chose, which is read back when the create's answer is lost. */
  private ClassicHttpResponse putCreate(ArtifactServiceClient client, CedarRequestContext context,
                                        CedarResourceType resourceType, CedarArtifactId identity, String content,
                                        String cleanupJob, ArtifactServerUtil.@Nullable ValueConstraintTransition transition)
      throws CedarProcessingException {
    String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, identity);
    String target = transition == null ? bindingTarget(url, resourceType, content)
        : ArtifactServerUtil.withValueConstraintTransition(url, transition);
    try {
      return client.put(target, context, content, null);
    } catch (ArtifactRequestNotSentException notSent) {
      // Nothing reached the artifact server, so there is nothing to read back.
      throw notSent;
    } catch (CedarDependencyUnavailableException lost) {
      try (ClassicHttpResponse stored = client.get(url, context)) {
        String etag = headerValue(stored, HttpHeaders.ETAG);
        EntityUtils.consume(stored.getEntity());
        if (stored.getCode() == HttpStatus.SC_OK && etag != null) {
          artifactCreateCleanupService().created(cleanupJob, identity.getId(), etag);
        } else {
          // The PUT may still be stored after this read. Its cleanup job holds the identity, and the relay
          // removes what is stored there later unless the graph registers it.
          log.warn("The create of {} lost its answer and reading it back answered {}; its cleanup job reads "
              + "the identity again and removes a document stored there later", identity.getId(),
              stored.getCode());
        }
      } catch (Exception unreadable) {
        log.warn("The create of {} lost its answer and could not be read back; its cleanup job reads the "
            + "identity again", identity.getId(), unreadable);
      }
      throw lost;
    }
  }

  /**
   * The identity a caller chose for an artifact a command is about to create.
   *
   * <p>A caller that may lose the answer chooses the identity itself, so that afterwards it can read the
   * identity to learn the outcome rather than repeat the write. The identity must be one this deployment
   * mints for the collection the new artifact belongs to. Anything else is refused before the command
   * reads or writes anything.
   */
  protected CedarArtifactId suppliedArtifactIdentity(String parameter, String value, CedarResourceType resourceType)
      throws CedarBadRequestException {
    String collection = linkedDataUtil.getLinkedDataId(resourceType, "");
    if (value == null || !value.startsWith(collection) || !linkedDataUtil.isValidId(value)) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("The " + parameter + " must be a full " + resourceType.getValue() + " identifier: "
              + collection + " followed by an identifier of the caller's choosing")
          .parameter(parameter, value));
    }
    return artifactId(value, resourceType);
  }

  /**
   * Refuses an identity that either store already holds, before anything is written; null when it is
   * free. A caller retrying a create it is unsure of reads this answer as "look again", since the
   * artifact there may be the one its earlier attempt created.
   */
  protected @Nullable Response occupiedIdentityRefusal(CedarRequestContext context, CedarResourceType resourceType,
                                             CedarArtifactId identity) throws CedarException {
    boolean occupied = dataServices.getFolderServiceSession(context).findArtifactById(identity) != null;
    if (!occupied) {
      String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, identity);
      try (ClassicHttpResponse stored = new ArtifactServiceClient(cedarConfig).get(url, context)) {
        String body = stored.getEntity() == null ? null : EntityUtils.toString(stored.getEntity(), StandardCharsets.UTF_8);
        if (stored.getCode() == HttpStatus.SC_OK) {
          occupied = true;
        } else if (stored.getCode() != HttpStatus.SC_NOT_FOUND) {
          throw new ArtifactServerRefusal(stored.getCode(), body);
        }
      } catch (CedarException e) {
        throw e;
      } catch (Exception e) {
        throw new CedarProcessingException(e);
      }
    }
    if (!occupied) {
      return null;
    }
    return CedarResponse.status(CedarResponseStatus.CONFLICT)
        .id(identity)
        .errorKey(CedarErrorKey.NODE_ALREADY_PRESENT)
        .message("The identifier already names an artifact; nothing was written")
        .parameter("@id", identity.getId())
        .build();
  }

  // Keep bound YAML unresolved until the normal destination and precondition checks have succeeded.
  protected String schemaRequestBody(String body, CedarResourceType kind) throws CedarException {
    return ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType()) ? body : artifactRequestBodyAsJson(body, kind);
  }

  protected final SchemaBindingWrite bindingWrite(CedarRequestContext c) {
    String collection = linkedDataUtil.getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, "");
    ValueConstraintCommandSource source = new ValueConstraintCommandSource(collection,
        vid -> {
          try {
            c.must(c.user()).have(CedarPermission.VALUE_CONSTRAINT_READ);
          } catch (org.metadatacenter.rest.exception.CedarAssertionException hidden) {
            return false;
          }
          return dataServices.getResourcePermissionServiceSession(c)
              .userHasCapability(vid, ResourceCapability.READ_RESOURCE);
        },
        vid -> valueConstraintAnswer(c,
            microserviceUrlUtil.getArtifact().getArtifactTypeWithId(CedarResourceType.VALUE_CONSTRAINT, vid)),
        (vid, version) -> valueConstraintAnswer(c,
            ValueConstraintEvaluation.exactVersionUrl(microserviceUrlUtil, vid, version)));
    return new SchemaBindingWrite(source, source);
  }

  protected final ValueConstraintCommandSource.Answer valueConstraintAnswer(CedarRequestContext c, String url)
      throws IOException, CedarException {
    return ValueConstraintEvaluation.read(cedarConfig, c, url);
  }

  /** A copy or successor is a new use, even if the actor can read the original schema's snapshot. */
  protected final @Nullable Response derivedBindingRefusal(CedarRequestContext context, CedarResourceType type,
                                                            String content) {
    if (!SchemaBindingWrite.schema(type) || !content.contains("\"_valueConstraintRef\"")) return null;
    try {
      bindingWrite(context).prepare(type, content, false, cedarConfig.getValueConstraintFeatures().isBindingWrites(), null);
      return null;
    } catch (SchemaBindingWrite.Refusal refusal) {
      return refusal.response;
    }
  }

  /**
   * The refusal of a value-constraint definition that states an intersection, a reference operand or an exclusion
   * while the deployment disables composition, or null. Every definition write and the standalone validation ask
   * it before anything else about the definition's rules.
   */
  protected final @Nullable Response compositionRefusal(JsonNode definition, CedarErrorKey errorKey) {
    return org.metadatacenter.util.artifact.ValueConstraintComposition.refusal(
        cedarConfig.getValueConstraintFeatures().isComposition(), definition, errorKey);
  }

  /**
   * The refusal of a value-constraint definition whose reference operands do not resolve, or that names a revision
   * the caller can not read, or null. An operand the stored revision already states at the same version is
   * retained: it was authorized when it was written, and is read as the exact published revision it identifies.
   */
  protected final @Nullable Response definitionReferenceRefusal(CedarRequestContext context, JsonNode definition,
                                                                @Nullable JsonNode stored, CedarErrorKey errorKey) {
    if (!ValueConstraintCopy.hasReferenceOperand(definition)) return null;
    try {
      bindingWrite(context).verifyDefinition(definition, errorKey,
          SchemaBindingWrite.newReferenceUses(definition, stored));
      return null;
    } catch (SchemaBindingWrite.Refusal refusal) {
      return refusal.response;
    }
  }

  // Only called after the write, copy or draft path has checked the exact sources under this caller.
  private static String bindingTarget(String url, CedarResourceType type, String content) {
    return bindingTarget(url, type, content, false);
  }

  private static String bindingTarget(String url, CedarResourceType type, String content, boolean detach) {
    if (!SchemaBindingWrite.schema(type)) return url;
    if (detach) url = ValueConstraintCopy.withDetachedBindings(url);
    if (content.contains("\"_valueConstraintRef\"")) url = ValueConstraintCopy.withResolvedBindings(url);
    return url;
  }

  private boolean detachBindingsRequested(CedarResourceType resourceType) throws CedarException {
    if (uriInfo == null || uriInfo.getQueryParameters() == null) return false;
    var values = uriInfo.getQueryParameters().get(org.metadatacenter.util.http.ValueConstraintQuery.DETACH);
    if (values == null || values.isEmpty()) return false;
    if (!SchemaBindingWrite.schema(resourceType) || values.size() != 1) {
      throw new org.metadatacenter.exception.CedarBadRequestException(
          new org.metadatacenter.error.CedarErrorPack()
              .errorKey(CedarErrorKey.INVALID_INPUT)
              .message(org.metadatacenter.util.http.ValueConstraintQuery.DETACH + " must be true or false"));
    }
    String raw = values.get(0);
    if ("true".equals(raw)) return true;
    if ("false".equals(raw)) return false;
    throw new org.metadatacenter.exception.CedarBadRequestException(
        new org.metadatacenter.error.CedarErrorPack()
            .errorKey(CedarErrorKey.INVALID_INPUT)
            .message(org.metadatacenter.util.http.ValueConstraintQuery.DETACH + " must be true or false"));
  }

  // Proxy methods for artifact types
  protected Response executeResourceCreationOnArtifactServerAndGraphDb(CedarRequestContext context, CedarResourceType resourceType, Optional<String> artifactId, Optional<String> folderId) throws CedarException {
    return executeResourceCreationOnArtifactServerAndGraphDb(context, resourceType, artifactId, folderId, context.request().getRequestBody().asJsonString());
  }

  protected Response executeResourceCreationOnArtifactServerAndGraphDb(CedarRequestContext context, CedarResourceType resourceType, Optional<String> artifactId, Optional<String> folderId,
                                                                       String content) throws CedarException {
    if (uriInfo != null && (resourceType == CedarResourceType.VALUE_CONSTRAINT || SchemaBindingWrite.schema(resourceType))) {
      Response refusal = ValueConstraintCopy.callerParameterRefusal(uriInfo.getQueryParameters(), resourceType.getValue());
      if (refusal != null) return refusal;
    }
    String folderIdS;

    CedarParameter folderIdP = context.request().wrapQueryParam(QP_FOLDER_ID, folderId);
    if (folderIdP.isEmpty()) {
      folderIdS = context.requireCedarUser().getHomeFolderId();
    } else {
      folderIdS = linkedDataUtil.resolveResourceId(CedarResourceType.FOLDER, folderIdP.stringValue());
    }

    CedarFolderId fid = CedarFolderId.build(folderIdS);

    userMustHaveCapabilityOnFolder(context, fid, ResourceCapability.CREATE_IN_FOLDER);

    if (SchemaBindingWrite.schema(resourceType)) {
      try {
        content = bindingWrite(context).prepare(resourceType, content, ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType()),
            cedarConfig.getValueConstraintFeatures().isBindingWrites(), null);
      } catch (SchemaBindingWrite.Refusal refusal) {
        return refusal.response;
      }
    }
    checkNameLength(resourceType, content);
    if (resourceType == CedarResourceType.VALUE_CONSTRAINT) {
      Response composition = compositionRefusal(readTreeOrMissing(content), CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
      if (composition != null) return composition;
      // Every reference of a new definition is a new use of the revision it identifies.
      Response refusal = definitionReferenceRefusal(context, readTreeOrMissing(content), null,
          CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED);
      if (refusal != null) return refusal;
    }
    if (resourceType.isVersioned()) {
      try {
        JsonNode requested = JsonMapper.STRICT_MAPPER.readTree(content);
        if ((requested.has("pav:version") && !"0.0.1".equals(requested.path("pav:version").asText()))
            || (requested.has("bibo:status") && !"bibo:draft".equals(requested.path("bibo:status").asText()))
            || !requested.path("pav:previousVersion").asText("").isEmpty()) {
          return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA)
              .message("New schema artifact series start at Draft 0.0.1 without a predecessor; use lifecycle commands to advance them").build();
        }
      } catch (IOException e) {
        return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA).build();
      }
    }

    Response unsupportedDoi = unsupportedDoiRefusal(content, resourceType);
    if (unsupportedDoi != null) {
      return unsupportedDoi;
    }
    if (ModelUtil.extractDOIFromResourceContent(content, resourceType) != null) {
      return CedarResponse.badRequest()
          .message("The doi can not be set with this call")
          .errorKey(CedarErrorKey.DOI_CAN_NOT_BE_SET)
          .build();
    }

    if (resourceType == CedarResourceType.INSTANCE) {
      JsonNode isBasedOnNode = readTreeOrMissing(content).path(ModelNodeNames.SCHEMA_IS_BASED_ON);
      if (isBasedOnNode.isTextual()) {
        requireReadableBasedOnTemplate(context, isBasedOnNode.asText());
      }
    }

    AtomicReference<Undo> undo = new AtomicReference<>();
    try {
      return describeUndo(createThenRegister(context, resourceType, artifactId, content, fid, undo), undo.get());
    } catch (CedarException e) {
      throw describeUndo(e, undo.get());
    }
  }

  /**
   * Stores a new artifact's document and then registers it in the graph. A document the graph does not
   * register is removed by the create's cleanup, and {@code undo} then receives what became of it, for
   * the failure the create is answered with.
   */
  private Response createThenRegister(CedarRequestContext context, CedarResourceType resourceType,
                                      Optional<String> artifactId, String content, CedarFolderId fid,
                                      AtomicReference<Undo> undo) throws CedarException {
    // Intent precedes the content request, including requests whose response never reaches us. A create
    // by PUT records the identity it writes at, so the relay can find a document stored there after a lost
    // answer, and fences this registration before it removes one.
    String cleanupJob = artifactCreateCleanupService().prepare(resourceType, "create",
        artifactId.map(chosen -> CedarArtifactId.build(chosen, resourceType)));
    boolean stored = false;
    String storedId = artifactId.orElse(null);
    boolean registered = false;
    try {
      ClassicHttpResponse templateProxyResponse = sendCreateToArtifactServer(context, resourceType,
          artifactId.map(chosen -> CedarArtifactId.build(chosen, resourceType)), content, cleanupJob);
      ProxyUtil.proxyResponseHeaders(templateProxyResponse, response);

      int statusCode = templateProxyResponse.getCode();
      if (statusCode != HttpStatus.SC_CREATED) {
        artifactCreateCleanupService().rejected(cleanupJob, statusCode);
        return generateStatusResponse(templateProxyResponse);
      } else {
        // artifact was created
        stored = true;
        HttpEntity templateProxyResponseEntity = templateProxyResponse.getEntity();
        if (templateProxyResponseEntity != null) {
          String templateEntityContent = EntityUtils.toString(templateProxyResponseEntity, StandardCharsets.UTF_8);
          JsonNode templateJsonNode = JsonMapper.STRICT_MAPPER.readTree(templateEntityContent);
          String id = ModelUtil.extractAtIdFromResource(resourceType, templateJsonNode).getValue();
          if (id == null) {
            throw new IllegalStateException("The artifact server answered a create with no identifier");
          }
          storedId = id;
          CedarArtifactId aid = artifactId(id, resourceType);
          artifactCreateCleanupService().created(cleanupJob, id, headerValue(templateProxyResponse, HttpHeaders.ETAG));

          JsonPointerValuePair namePair = ModelUtil.extractNameFromResource(resourceType, templateJsonNode);
          JsonPointerValuePair descriptionPair = ModelUtil.extractDescriptionFromResource(resourceType, templateJsonNode);
          JsonPointerValuePair identifierPair = ModelUtil.extractIdentifierFromResource(resourceType, templateJsonNode);

          FolderServiceSession folderSession = dataServices.getFolderServiceSession(context);

          CedarParameter name = new CedarInPlaceParameter("name", namePair.getValue());
          name.trim();
          context.must(name).be(NonEmpty);

          CedarParameter versionP = new CedarInPlaceParameter("version", ModelUtil.extractVersionFromResource(resourceType, templateJsonNode).getValue());
          CedarParameter publicationStatusP = new CedarInPlaceParameter("publicationStatus", ModelUtil.extractPublicationStatusFromResource(resourceType, templateJsonNode).getValue());
          CedarParameter isBasedOnP = new CedarInPlaceParameter("isBasedOn", ModelUtil.extractIsBasedOnFromInstance(templateJsonNode).getValue());

          if (resourceType.isVersioned()) {
            context.must(versionP).be(NonEmpty);
            context.must(publicationStatusP).be(NonEmpty);
          }
          if (resourceType == CedarResourceType.INSTANCE) {
            context.must(isBasedOnP).be(NonEmpty);
          }

          if (CedarResourceTypeUtil.isNotValidForRestCall(resourceType)) {
            return CedarResponse.badRequest()
                .message("You passed an illegal resourceType:'" + resourceType + "'. The allowed values are:" + CedarResourceTypeUtil.getValidResourceTypesForRestCalls())
                .errorKey(CedarErrorKey.INVALID_RESOURCE_TYPE)
                .parameter("invalidResourceTypes", resourceType)
                .parameter("allowedResourceTypes", CedarResourceTypeUtil.getValidResourceTypeValuesForRestCalls())
                .build();
          }

          String versionString = versionP.stringValue();
          // Only a versioned artifact carries a version, which the assertion above requires.
          ResourceVersion version = versionString == null ? null : ResourceVersion.forValue(versionString);

          String publicationStatusString = publicationStatusP.stringValue();
          BiboStatus publicationStatus = BiboStatus.forValue(publicationStatusString);

          String isBasedOnString = isBasedOnP.stringValue();
          // Only an instance is based on a template, which the assertion above requires.
          CedarTemplateId ibo = isBasedOnString == null ? null : CedarTemplateId.build(isBasedOnString);

          CedarParameter description = new CedarInPlaceParameter("description", descriptionPair.getValue());
          description.trim();
          CedarParameter identifier = new CedarInPlaceParameter("identifier", identifierPair.getValue());
          identifier.trim();

          // Later we will guarantee some kind of uniqueness for the artifact names
          // Currently we allow duplicate names, the id is the PK
          FolderServerArtifact brandNewResource = GraphDbObjectBuilder.forResourceType(resourceType, aid, presentValue(name), description.stringValue(), identifier.stringValue(), version,
              publicationStatus);
          if (brandNewResource instanceof FolderServerSchemaArtifact schemaArtifact) {
            schemaArtifact.setLatestVersion(true);
            schemaArtifact.setLatestDraftVersion(publicationStatus == BiboStatus.DRAFT);
            schemaArtifact.setLatestPublishedVersion(publicationStatus == BiboStatus.PUBLISHED);
          }
          if (brandNewResource instanceof FolderServerInstanceArtifact brandNewInstance) {
            brandNewInstance.setIsBasedOn(ibo);
          }
          String sourceHash = context.getSourceHashHeader();
          if (sourceHash != null) {
            brandNewResource.setSourceHash(sourceHash);
          }
          if (resourceType.supportsDOI()) {
            JsonPointerValuePair doiPair = ModelUtil.extractDOIFromResource(templateJsonNode);
            String doi = doiPair.getValue();
            if (doi != null) {
              brandNewResource.setDOI(doi);
            }
          }
          FolderServerArtifact newResource = folderSession.createResourceWithCleanup(brandNewResource, fid, cleanupJob,
              org.metadatacenter.server.ArtifactCreationProvenance.fromDocument(templateJsonNode),
              inclusionContent(resourceType, templateEntityContent));

          if (newResource == null) {
            return CedarResponse.badRequest()
                .parameter("id", id)
                .parameter("parentId", fid.getId())
                .parameter("resourceType", resourceType.getValue())
                .errorKey(CedarErrorKey.RESOURCE_NOT_CREATED)
                .message("The artifact was not created!")
                .build();
          }
          registered = true;
          // Registration retired cleanup in its graph transaction; downstream failures cannot undo it.
          UriBuilder builder = uriInfo.getAbsolutePathBuilder();
          URI uri = builder.path(CedarUrlUtil.urlEncode(linkedDataUtil.resourcePathId(resourceType, id))).build();
          // The registration committed the artifact's inclusion edges and search document as pending work.
          // It is done here so the artifact can be found at once, and what fails is tried again later.
          completeArtifactProjection(aid, context);
          return Response.created(uri).entity(templateJsonNode).build();
        } else {
          return CedarResponse.internalServerError().errorKey(CedarErrorKey.RESOURCE_NOT_CREATED).build();
        }
      }
    } catch (CedarException e) {
      // Already classified: the error pack carries its own status and message (for example the
      // NonEmpty check on a versioned artifact created without pav:version, which is a 400). Wrapping
      // it in a CedarProcessingException would discard that status and report the client's mistake as
      // a 500 — the field-with-no-version case did exactly that, because the artifact server accepts a
      // field with no version where it rejects a template or element. Rethrow it unchanged.
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    } finally {
      artifactCreateCleanupService().cleanupNow(cleanupJob, context);
      if (stored && !registered) {
        undo.set(undoOfUnregisteredCreate(context, resourceType, storedId));
      }
    }
  }

  protected Response generateStatusResponse(ClassicHttpResponse proxyResponse) throws CedarProcessingException {
    int statusCode = proxyResponse.getCode();
    HttpEntity entity = proxyResponse.getEntity();
    if (entity != null) {
      try {
        return Response.status(statusCode).entity(entity.getContent()).build();
      } catch (Exception e) {
        throw new CedarProcessingException(e);
      }
    } else {
      return Response.status(statusCode).build();
    }
  }

  protected Response executeResourceGetByProxyFromArtifactServer(CedarResourceType resourceType, String id, CedarRequestContext context) throws CedarProcessingException {
    return ArtifactProxy.executeResourceGetByProxyFromArtifactServer(cedarConfig, response, resourceType, id, Optional.empty(), context);
  }

  // YAML content negotiation

  protected Optional<MediaType> negotiatedArtifactResponseType() {
    return ArtifactYamlTranscoder.negotiateResponseType(httpHeaders.getAcceptableMediaTypes());
  }

  /**
   * Serves an artifact GET honoring the Accept header: JSON is proxied through from the artifact
   * server as before; YAML is produced by converting the stored JSON on the fly. An Accept header
   * matching neither supported type yields 406 Not Acceptable. An artifact the artifact library can
   * not read has no YAML form, so a YAML read of one answers with its JSON where the Accept header
   * admits JSON, and is refused where it does not.
   */
  protected Response executeArtifactGetNegotiated(CedarRequestContext context, CedarResourceType resourceType, CedarArtifactId id, Optional<Boolean> compact) throws CedarException {
    Optional<String> format = Optional.ofNullable(uriInfo.getQueryParameters().getFirst("format"));
    if (resourceType == CedarResourceType.INSTANCE && format.isEmpty() && ArtifactYamlTranscoder.APPLICATION_NQUADS_TYPE.equals(
        ArtifactYamlTranscoder.negotiateInstanceResponseType(httpHeaders.getAcceptableMediaTypes()).orElse(null))) {
      format = Optional.of("rdf-nquad");
    }
    if (format.isPresent()) {
      return org.metadatacenter.proxy.ArtifactProxy.executeResourceGetByProxyFromArtifactServer(
          cedarConfig, response, resourceType, id.getId(), format, compact, context);
    }
    Optional<MediaType> responseType = negotiatedArtifactResponseType();
    if (responseType.isEmpty()) {
      return notAcceptableArtifactFormatResponse();
    }
    if (ArtifactYamlTranscoder.isJson(responseType.get())) {
      return executeResourceGetByProxyFromArtifactServer(resourceType, id.getId(), context);
    }
    String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, id);
    ClassicHttpResponse proxyResponse = new ArtifactServiceClient(cedarConfig).get(url, context);
    if (proxyResponse.getCode() != HttpStatus.SC_OK) {
      return relayedReadRefusal(proxyResponse);
    }
    JsonNode artifactNode = readArtifact(proxyResponse);
    String canonicalEtag = headerValue(proxyResponse, HttpHeaders.ETAG);
    return yamlArtifactResponse(id, resourceType, artifactNode, canonicalEtag, responseType.get(),
        compact.isPresent() && compact.get());
  }

  /**
   * An artifact's JSON rendered in the YAML media type a read negotiated, with the representation's own ETag. An
   * artifact the artifact library can not read has no YAML form, so it answers with its JSON where the Accept header
   * admits JSON, and is refused where it does not.
   */
  protected Response yamlArtifactResponse(CedarArtifactId id, CedarResourceType resourceType, JsonNode artifactNode,
                                          @Nullable String canonicalEtag, MediaType yamlType,
                                          boolean compactRepresentation) {
    response.setHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT);
    String yamlContent;
    try {
      yamlContent = ArtifactYamlTranscoder.jsonToYaml(artifactNode, resourceType, compactRepresentation);
    } catch (ArtifactYamlTranscoder.UnreadableArtifactException e) {
      if (!acceptsJson()) {
        return noYamlFormResponse(id.getId(), resourceType, e);
      }
      response.setHeader(HttpHeaders.ETAG, canonicalEtag);
      return CedarResponse.ok()
          .header(HttpHeaders.ETAG, canonicalEtag)
          .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
          .type(MediaType.APPLICATION_JSON)
          .entity(artifactNode)
          .build();
    }
    String yamlEtag = representationEtag(canonicalEtag,
        ArtifactYamlTranscoder.representation(compactRepresentation));
    response.setHeader(HttpHeaders.ETAG, yamlEtag);
    return CedarResponse.ok()
        .header(HttpHeaders.ETAG, yamlEtag)
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        .type(yamlType.toString())
        .entity(yamlContent)
        .build();
  }

  /**
   * Serves an artifact as a file to save, in the representation the Accept header negotiates, which
   * is the one a GET of the artifact would answer with. The four kinds each parsed the header for
   * themselves: a wildcard such as {@code application/*} was refused as an invalid resource type, a
   * preference for YAML over JSON was read as a request for JSON, and YAML was labelled
   * {@code application/x-yaml} whichever YAML type was asked for.
   */
  protected Response downloadArtifact(CedarRequestContext context, CedarResourceType resourceType, CedarArtifactId id,
                                      Optional<Boolean> compact) throws CedarException {
    Response rendered = executeArtifactGetNegotiated(context, resourceType, id, compact);
    if (rendered.getStatus() != 200) return rendered;
    // getUUID returns null only for a null resource ID. A successful read has a concrete artifact ID.
    String fileStem = Objects.requireNonNull(linkedDataUtil.getUUID(id.getId(), resourceType));
    return attachment(conditionalRead(rendered, downloadRequest), fileStem);
  }

  static Response attachment(Response selected, String fileStem) {
    if (selected.getStatus() != 200) return selected;
    MediaType media = selected.getMediaType();
    String extension = ArtifactYamlTranscoder.isYaml(media) ? ".yaml"
        : ArtifactYamlTranscoder.APPLICATION_NQUADS_TYPE.isCompatible(media) ? ".nq" : ".json";
    return Response.fromResponse(selected)
        .header(HttpHeaders.VARY, null).header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        .header("Content-Disposition", "attachment; filename=\""
            + fileStem + extension + "\"").build();
  }

  @jakarta.ws.rs.core.Context
  private jakarta.ws.rs.core.Request downloadRequest;

  /** As below, against the request being served. */
  protected Response conditionalRead(Response result) throws CedarException {
    return conditionalRead(result, downloadRequest);
  }

  // Check the selected representation only after the permission and capability checks. The proxy
  // copies a JSON tag to the servlet response while the YAML renderer supplies it on the result.
  protected Response conditionalRead(Response result, jakarta.ws.rs.core.Request request) throws CedarException {
    if (result.getStatus() != 200) return result;
    String tag = result.getHeaderString(HttpHeaders.ETAG);
    if (tag == null) tag = response.getHeader(HttpHeaders.ETAG);
    if (tag == null) return result;
    var etag = jakarta.ws.rs.core.EntityTag.valueOf(tag);
    var conditional = request.evaluatePreconditions(etag);
    if (conditional != null) {
      if (result.getEntity() instanceof java.io.InputStream stream) {
        try {
          stream.close();
        } catch (java.io.IOException e) {
          throw new org.metadatacenter.exception.CedarProcessingException(e);
        }
      }
      return conditional.tag(etag).header(HttpHeaders.VARY, HttpHeaders.ACCEPT).build();
    }
    return result;
  }

  /**
   * The artifact server's refusal of a read, with its status and its explanation. The explanation is
   * the artifact server's JSON, and is labelled so: left unlabelled, it took the type the Accept
   * header negotiated, and a client that asked for YAML was handed JSON it was told was YAML.
   */
  private Response relayedReadRefusal(ClassicHttpResponse proxyResponse) throws CedarProcessingException {
    ProxyUtil.proxyResponseHeaders(proxyResponse, response);
    HttpEntity entity = proxyResponse.getEntity();
    String type = entity == null || entity.getContentType() == null ? MediaType.APPLICATION_JSON : entity.getContentType();
    return Response.fromResponse(generateStatusResponse(proxyResponse)).type(type).build();
  }

  private static JsonNode readArtifact(ClassicHttpResponse proxyResponse) throws CedarProcessingException {
    try {
      return JsonMapper.STRICT_MAPPER.readTree(EntityUtils.toString(proxyResponse.getEntity(), StandardCharsets.UTF_8));
    } catch (IOException | ParseException e) {
      throw new CedarProcessingException(e);
    }
  }

  /** Whether the request accepts JSON at all, as a read falls back to when it can not produce YAML. */
  protected boolean acceptsJson() {
    return ArtifactYamlTranscoder.acceptsJson(httpHeaders.getAcceptableMediaTypes());
  }

  protected Response noYamlFormResponse(String id, CedarResourceType resourceType,
                                        ArtifactYamlTranscoder.UnreadableArtifactException e) {
    response.setHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT);
    return Response.fromResponse(ArtifactYamlTranscoder.noYamlFormResponse(id, resourceType, e))
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        .build();
  }

  /**
   * Rejects the compact query parameter on write operations. On GET and download it selects the
   * lossy compact YAML rendering; on a write it can only signal a misunderstanding, since write
   * responses always render the full form and compact bodies are rejected, so ignoring it
   * silently would suggest it took effect.
   */
  protected void rejectCompactOnWriteOperations(Optional<Boolean> compactParam) throws CedarBadRequestException {
    if (compactParam.isPresent()) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .message("The compact parameter is not supported on write operations: write responses always render "
              + "the full form, and the compact form can not be stored. "
              + "See https://metadatacenter.readthedocs.io/en/latest/yaml-spec/minimal-and-full/"));
    }
  }

  /**
   * Prepares a POST/PUT request body for the artifact server, which stores JSON only. A body sent
   * with Content-Type application/yaml (or application/x-yaml) is converted to JSON. Any other
   * body is treated as JSON exactly as CedarRequestBody did before: an empty body reads as an
   * empty object, a malformed body is a bad request, and the body is forwarded in normalized form.
   */
  protected String artifactRequestBodyAsJson(String requestBody, CedarResourceType resourceType) throws CedarException {
    return artifactRequestBodyAsJson(requestBody, resourceType, null);
  }

  /**
   * As above, with the template lookup a YAML instance needs to be completed against. Only the
   * instance resource passes one; see {@link ArtifactYamlTranscoder#yamlToJsonString} for why the
   * completion belongs to the YAML path alone. It has to happen here rather than on the artifact
   * server: this server forwards JSON, so by the time the request arrives there nothing can tell it
   * was authored as YAML — the same reason a verbatim YAML write is refused up front.
   */
  protected String artifactRequestBodyAsJson(String requestBody, CedarResourceType resourceType,
                                             ArtifactYamlTranscoder.@Nullable TemplateResolver templateResolver)
      throws CedarException {
    if (ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType())) {
      try {
        return ArtifactYamlTranscoder.yamlToJsonString(requestBody, resourceType, templateResolver);
      } catch (ArtifactYamlTranscoder.CompactYamlBodyException e) {
        throw new CedarBadRequestException(e.getMessage(), e);
      } catch (IOException e) {
        if (e.getCause() instanceof CedarException cedarException) {
          throw cedarException;
        }
        throw new CedarBadRequestException("There was an error converting the YAML request body to JSON", e);
      } catch (Exception e) {
        throw new CedarBadRequestException("There was an error converting the YAML request body to JSON", e);
      }
    }
    if (requestBody == null || requestBody.isEmpty()) {
      return "{}";
    }
    try {
      return JsonMapper.STRICT_MAPPER.writeValueAsString(JsonMapper.STRICT_MAPPER.readTree(requestBody));
    } catch (JsonProcessingException e) {
      throw new CedarBadRequestException("There was an error deserializing the request body", e);
    }
  }

  /**
   * A verbatim write promises to store the JSON document supplied by the caller. YAML cannot satisfy
   * that promise: this server transcodes it before forwarding the request, and the artifact server
   * consequently sees only JSON and cannot tell that the original body was YAML.
   */
  protected void rejectYamlVerbatimWrite(boolean verbatim) throws CedarBadRequestException {
    if (verbatim && ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType())) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .errorKey(CedarErrorKey.VERBATIM_WRITE_REFUSED)
          .message("A verbatim write needs a JSON body: a YAML body is transcoded, so what would be "
              + "stored is not what was sent"));
    }
  }

  /**
   * Applies Accept-header negotiation to a POST/PUT response. When the client asked for YAML and
   * the response carries the artifact's JSON, the entity is re-rendered as YAML. Responses whose
   * entity is not artifact JSON (errors, graph metadata) are returned unchanged.
   */
  protected Response negotiateArtifactResponse(Response jsonResponse, CedarResourceType resourceType) {
    Response negotiated = ArtifactYamlTranscoder.negotiatedArtifactResponse(
        jsonResponse, resourceType, negotiatedArtifactResponseType());
    Response.ResponseBuilder responseBuilder = Response.fromResponse(negotiated)
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT);
    response.setHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT);
    if (Response.Status.Family.familyOf(negotiated.getStatus()) == Response.Status.Family.SUCCESSFUL) {
      String representation = null;
      if (ArtifactYamlTranscoder.isYaml(negotiated.getMediaType())) {
        representation = ArtifactYamlTranscoder.representation(false);
      } else if (!(jsonResponse.getEntity() instanceof JsonNode)) {
        // Resource-server writes return the graph record, not the stored artifact bytes served by
        // GET. Keep its validator distinct while retaining the artifact revision for If-Match.
        representation = "resource-record";
      }
      if (representation != null) {
        String representationEtag = representationEtag(response.getHeader(HttpHeaders.ETAG), representation);
        response.setHeader(HttpHeaders.ETAG, representationEtag);
        responseBuilder.header(HttpHeaders.ETAG, null).header(HttpHeaders.ETAG, representationEtag);
      }
    }
    return responseBuilder.build();
  }

  protected static @Nullable String representationEtag(@Nullable String currentEtag, String representation) {
    if (currentEtag == null) {
      return null;
    }
    RevisionPrecondition currentRevision = RevisionPreconditionParser.parse(currentEtag);
    if (currentRevision.revisions().size() == 1) {
      return RevisionPreconditionParser.format(currentRevision.revisions().iterator().next(), representation);
    }
    return currentEtag;
  }

  /**
   * Verifies that the caller may read the template an instance references via {@code schema:isBasedOn}.
   * Without this check, {@link #templateResolverFor} and the artifact server's validation and creation
   * endpoints would read a private template directly from storage using the internal service key,
   * leaking its field structure and allowing cross-tenant instantiation.
   */
  protected void requireReadableBasedOnTemplate(CedarRequestContext context, @Nullable String templateRef)
      throws CedarException {
    if (templateRef == null || templateRef.isBlank()) {
      return;
    }
    CedarTemplateId templateId = CedarTemplateId.build(templateRef);
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(context);
    if (permissionSession.userHasCapability(templateId, ResourceCapability.READ_RESOURCE)) {
      return;
    }
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(context);
    if (folderSession.findArtifactById(templateId) != null) {
      throw new CedarPermissionException("You do not have the required capability on the artifact")
          .errorKey(CedarErrorKey.NO_READ_ACCESS_TO_ARTIFACT)
          .parameter("requiredCapability", ResourceCapability.READ_RESOURCE)
          .parameter("resourceId", templateId);
    }
    throw new CedarBadRequestException(
        new CedarErrorPack()
            .message("The artifact that this instance is based on can not be found.")
            .parameter(ModelNodeNames.SCHEMA_IS_BASED_ON, templateRef)
            .errorKey(CedarErrorKey.INVALID_INPUT));
  }

  /**
   * Reads a template from the artifact server, for completing a YAML instance against it. Returns
   * null when the artifact server does not answer with one, which the transcoder reports as the
   * instance naming a template that can not be found.
   */
  protected ArtifactYamlTranscoder.TemplateResolver templateResolverFor(CedarRequestContext context) {
    return templateIri -> {
      try {
        requireReadableBasedOnTemplate(context, templateIri);
      } catch (CedarException e) {
        throw new IOException(e);
      }
      String url = microserviceUrlUtil.getArtifact()
          .getArtifactTypeWithId(CedarResourceType.TEMPLATE, templateIri, Optional.empty());
      try {
        ClassicHttpResponse proxyResponse = new ArtifactServiceClient(cedarConfig).get(url, context);
        if (proxyResponse.getCode() != HttpStatus.SC_OK) {
          return null;
        }
        return JsonMapper.STRICT_MAPPER.readTree(
            EntityUtils.toString(proxyResponse.getEntity(), StandardCharsets.UTF_8));
      } catch (ParseException | CedarProcessingException e) {
        throw new IOException(e);
      }
    };
  }

  protected Response notAcceptableArtifactFormatResponse() {
    return CedarResponse.notAcceptable()
        .message("None of the media types in the Accept header can be produced")
        .parameter("allowed media types", Arrays.toString(new String[]{MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML}))
        .build();
  }

  protected Response getDetails(CedarRequestContext context, CedarArtifactId id) throws CedarException {
    userMustHaveCapabilityOnArtifact(context, id, ResourceCapability.READ_RESOURCE);

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(context);
    VersionedResource<FolderServerArtifact> snapshot = folderSession.findVersionedArtifactById(id);
    if (snapshot == null) {
      return CedarResponse.notFound().id(id).errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
          .message("The artifact details can not be found by id").build();
    }
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(context);
    FolderServerArtifactCurrentUserReport resource = GraphDbPermissionReader.getArtifactCurrentUserReportForResource(
        context, folderSession, permissionSession, snapshot.resource());
    ProvenanceNameUtil.addProvenanceDisplayName(resource);
    return CedarResponse.ok()
        .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(snapshot.revision()))
        .entity(resource).build();
  }

  protected Response executeResourceCreateOrUpdateViaPut(CedarRequestContext context, CedarResourceType resourceType, CedarArtifactId id, Optional<String> folderId) throws CedarException {
    return executeResourceCreateOrUpdateViaPut(context, resourceType, id, folderId, context.request().getRequestBody().asJsonString());
  }

  protected Response executeResourceCreateOrUpdateViaPut(CedarRequestContext context, CedarResourceType resourceType, CedarArtifactId id, Optional<String> folderId, String content) throws CedarException {
    return executeResourceCreateOrUpdateViaPut(context, resourceType, id, folderId, content, false);
  }

  protected Response executeResourceCreateOrUpdateViaPut(CedarRequestContext context, CedarResourceType resourceType, CedarArtifactId id, Optional<String> folderId, String content, boolean verbatim) throws CedarException {
    return executeResourceCreateOrUpdateViaPut(context, resourceType, id, folderId, content, verbatim,
        context.getIfMatchHeader());
  }

  protected Response executeResourceCreateOrUpdateViaPut(CedarRequestContext context, CedarResourceType resourceType,
                                                          CedarArtifactId id, Optional<String> folderId, String content,
                                                          boolean verbatim, @Nullable String expectedEtag) throws CedarException {
    return executeResourceCreateOrUpdateViaPut(context, resourceType, id, folderId, content, verbatim, expectedEtag, false);
  }

  /** As above. {@code allowBreakingUpdate} saves a template edit that its instances would otherwise prevent. */
  protected Response executeResourceCreateOrUpdateViaPut(CedarRequestContext context, CedarResourceType resourceType,
                                                          CedarArtifactId id, Optional<String> folderId, String content,
                                                          boolean verbatim, @Nullable String expectedEtag,
                                                          boolean allowBreakingUpdate) throws CedarException {
    if (uriInfo != null && (resourceType == CedarResourceType.VALUE_CONSTRAINT || SchemaBindingWrite.schema(resourceType))) {
      Response refusal = ValueConstraintCopy.callerParameterRefusal(uriInfo.getQueryParameters(), resourceType.getValue());
      if (refusal != null) return refusal;
    }
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(context);
    FolderServerArtifact folderServerOldResource = folderSession.findArtifactById(id);

    if (folderServerOldResource != null) {
      CedarPermission updatePermission = CedarPermission.getUpdateForArtifactType(resourceType);
      if (updatePermission == null) {
        throw new IllegalStateException("The type " + resourceType + " is not an artifact type");
      }
      context.must(context.user()).have(updatePermission);
      if (expectedEtag == null || RevisionPreconditionParser.isAbsent(expectedEtag)) {
        return CedarResponse.preconditionRequired()
            .id(id)
            .errorKey(CedarErrorKey.ARTIFACT_PRECONDITION_REQUIRED)
            .message("Updating an existing artifact requires the ETag returned by GET in If-Match")
            .build();
      }
      userMustHaveCapabilityOnArtifact(context, id, ResourceCapability.UPDATE_RESOURCE);
      return executeResourceUpdateOnArtifactServerAndGraphDb(context, resourceType, id, content, verbatim,
          expectedEtag, allowBreakingUpdate);
    } else {
      CedarPermission createPermission = CedarPermission.getCreateForArtifactType(resourceType);
      if (createPermission == null) {
        throw new IllegalStateException("The type " + resourceType + " is not an artifact type");
      }
      context.must(context.user()).have(createPermission);
      if (expectedEtag != null && !expectedEtag.isBlank()) {
        return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
            .id(id)
            .errorKey(CedarErrorKey.ARTIFACT_HAS_MOVED_ON)
            .message("The artifact no longer exists")
            .build();
      }
      // A verbatim write replaces a document this server already holds. Routing it to creation instead
      // would answer 201 to a request that asserted the artifact exists, so a mistyped identifier would
      // leave a copy under an identifier nothing refers to.
      if (verbatim) {
        return CedarResponse.notFound()
            .id(id)
            .errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
            .message("A verbatim write replaces an existing artifact; this one does not exist")
            .build();
      }
      return executeResourceCreationOnArtifactServerAndGraphDb(context, resourceType, Optional.of(id.getId()), folderId, content);
    }
  }

  /** The document an update replaces, with the ETag it was read at. */
  private record StoredRevision(String etag, ObjectNode document) {
  }

  /**
   * The stored document an update replaces, provided it is still the revision the caller named.
   *
   * @throws SchemaBindingWrite.Refusal 412 when the artifact has moved on, 503 when it can not be read
   */
  private StoredRevision storedRevision(CedarRequestContext context, CedarResourceType resourceType,
                                        CedarArtifactId id, @Nullable String expectedEtag)
      throws CedarException, IOException {
    String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, id);
    try (ClassicHttpResponse stored = new ArtifactServiceClient(cedarConfig).get(url, context)) {
      if (stored.getCode() != 200 || stored.getEntity() == null) throw SchemaBindingWrite.unavailable();
      String tag = headerValue(stored, HttpHeaders.ETAG);
      if (tag == null || expectedEtag == null || RevisionPreconditionParser.parse(tag).revisions().stream()
          .noneMatch(RevisionPreconditionParser.parse(expectedEtag)::matches)) {
        throw new SchemaBindingWrite.Refusal(CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED).id(id)
            .errorKey(CedarErrorKey.ARTIFACT_HAS_MOVED_ON).message("The artifact has changed").build());
      }
      var prior = JsonMapper.STRICT_MAPPER.readTree(stored.getEntity().getContent());
      if (!(prior instanceof ObjectNode before)) throw SchemaBindingWrite.unavailable();
      return new StoredRevision(tag, before);
    }
  }

  /** Refuses a document whose name the graph could not store, before either store is written. */
  private static void checkNameLength(CedarResourceType resourceType, String content) throws CedarException {
    NameLength.check(ModelUtil.extractNameFromResource(resourceType, readTreeOrMissing(content)).getValue());
  }

  /** The JSON tree of a request body, or a missing node when it is not JSON; the write refuses it later. */
  protected static JsonNode readTreeOrMissing(String content) {
    try {
      JsonNode tree = JsonMapper.STRICT_MAPPER.readTree(content);
      return tree == null ? MissingNode.getInstance() : tree;
    } catch (IOException e) {
      return MissingNode.getInstance();
    }
  }

  protected Response executeResourceUpdateOnArtifactServerAndGraphDb(CedarRequestContext context, CedarResourceType resourceType, CedarArtifactId id, String content) throws CedarException {
    return executeResourceUpdateOnArtifactServerAndGraphDb(context, resourceType, id, content, false);
  }

  protected Response executeResourceUpdateOnArtifactServerAndGraphDb(CedarRequestContext context, CedarResourceType resourceType, CedarArtifactId id, String content, boolean verbatim) throws CedarException {
    return executeResourceUpdateOnArtifactServerAndGraphDb(context, resourceType, id, content, verbatim,
        context.getIfMatchHeader());
  }

  protected Response executeResourceUpdateOnArtifactServerAndGraphDb(CedarRequestContext context,
                                                                       CedarResourceType resourceType,
                                                                       CedarArtifactId id, String content,
                                                                       boolean verbatim, @Nullable String expectedEtag)
      throws CedarException {
    return executeResourceUpdateOnArtifactServerAndGraphDb(context, resourceType, id, content, verbatim, expectedEtag,
        false);
  }

  protected Response executeResourceUpdateOnArtifactServerAndGraphDb(CedarRequestContext context,
                                                                       CedarResourceType resourceType,
                                                                       CedarArtifactId id, String content,
                                                                       boolean verbatim, @Nullable String expectedEtag,
                                                                       boolean allowBreakingUpdate)
      throws CedarException {
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(context);
    FolderServerArtifact folderServerOldResource = folderSession.findArtifactById(id);

    if (folderServerOldResource == null) {
      return CedarResponse.notFound()
          .errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
          .message("The artifact can not be found by @id!")
          .parameter("@id", id)
          .build();
    }

    // Publication makes an artifact immutable to ordinary editing, which is what the status is for.
    // A verbatim write is not editing: it stores a document a privileged caller has already stated in
    // full, stamping no provenance and minting no identifier, and it is how a defect that lives in the
    // stored representation is corrected. A published artifact carrying such a defect would otherwise
    // keep it permanently, since the only other route mints a new version to record a change nobody
    // authored. The verbatim permission is the gate, and the caller has been checked for it already.
    if (folderServerOldResource instanceof FolderServerSchemaArtifact artifact) {
      if (artifact.getPublicationStatus() == BiboStatus.PUBLISHED && !verbatim) {
        return CedarResponse.badRequest()
            .errorKey(CedarErrorKey.PUBLISHED_ARTIFACT_CAN_NOT_BE_CHANGED)
            .message("The artifact can not be changed since it is published!")
            .parameter("name", folderServerOldResource.getName())
            .build();
      }
    }

    boolean detachBindings = detachBindingsRequested(resourceType);
    if (SchemaBindingWrite.schema(resourceType)) {
      boolean yaml = ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType());
      try {
        if (yaml || detachBindings || SchemaBindingWrite.bound(JsonMapper.STRICT_MAPPER.readTree(content))) {
          StoredRevision stored = storedRevision(context, resourceType, id, expectedEtag);
          expectedEtag = stored.etag();
          content = bindingWrite(context).prepare(resourceType, content, yaml,
              cedarConfig.getValueConstraintFeatures().isBindingWrites(), stored.document(), detachBindings);
        }
      } catch (SchemaBindingWrite.Refusal refusal) {
        return refusal.response;
      } catch (IOException e) {
        throw new CedarProcessingException(e);
      }
    }
    checkNameLength(resourceType, content);
    if (resourceType == CedarResourceType.VALUE_CONSTRAINT && !verbatim) {
      JsonNode requested = readTreeOrMissing(content);
      Response composition = compositionRefusal(requested, CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
      if (composition != null) return composition;
      if (ValueConstraintCopy.hasReferenceOperand(requested)) {
        try {
          // A reference the stored revision already states is retained; any other is a new use.
          StoredRevision stored = storedRevision(context, resourceType, id, expectedEtag);
          expectedEtag = stored.etag();
          Response refusal = definitionReferenceRefusal(context, requested, stored.document(),
              CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
          if (refusal != null) return refusal;
        } catch (SchemaBindingWrite.Refusal refusal) {
          return refusal.response;
        } catch (IOException e) {
          throw new CedarProcessingException(e);
        }
      }
    }

    if (folderServerOldResource instanceof FolderServerSchemaArtifact schemaArtifact && !verbatim) {
      try {
        JsonNode requested = JsonMapper.STRICT_MAPPER.readTree(content);
        String previous = schemaArtifact.getPreviousVersion() == null ? null : schemaArtifact.getPreviousVersion().getId();
        BiboStatus storedStatus = schemaArtifact.getPublicationStatus();
        if (storedStatus == null) {
          throw new IllegalStateException("The schema artifact " + id + " has no publication status");
        }
        if (!Objects.equals(schemaArtifact.getVersion().getValue(), requested.path("pav:version").asText(null))
            || !Objects.equals(storedStatus.getValue(), requested.path("bibo:status").asText(null))
            || !Objects.equals(previous, requested.path("pav:previousVersion").asText(null))) {
          return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA)
              .message("Version, publication status and predecessor are maintained by lifecycle commands").build();
        }
      } catch (IOException e) {
        return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA).build();
      }
    }

    Response unsupportedDoi = unsupportedDoiRefusal(content, resourceType);
    if (unsupportedDoi != null) {
      return unsupportedDoi;
    }
    String doiInRequest = ModelUtil.extractDOIFromResourceContent(content, resourceType);

    // The doi is minted elsewhere and may not be changed here, but an unchanged one must be allowed
    // through: refusing every request that merely carries a doi made reading an artifact and writing it
    // back unmodified impossible. Compare against what is stored, and refuse only a real difference.
    // Dropping the doi counts as a difference: the artifact server replaces the whole document, so a
    // request that omits it would otherwise delete it.
    if (resourceType.supportsDOI()) {
      String storedDoi = folderServerOldResource.getDOI();
      if (!Objects.equals(emptyToNull(doiInRequest), emptyToNull(storedDoi))) {
        return CedarResponse.badRequest()
            .message("The doi can not be altered with this call")
            .errorKey(CedarErrorKey.DOI_CAN_NOT_BE_ALTERED)
            .parameter("doiInRequest", doiInRequest)
            .parameter("storedDoi", storedDoi)
            .build();
      }
    }

    if (resourceType == CedarResourceType.INSTANCE && !verbatim) {
      JsonNode isBasedOnNode = readTreeOrMissing(content).path(ModelNodeNames.SCHEMA_IS_BASED_ON);
      if (isBasedOnNode.isTextual()) {
        String requestedTemplate = isBasedOnNode.asText();
        String currentTemplate = (folderServerOldResource instanceof FolderServerInstanceArtifact existing
            && existing.getIsBasedOn() != null)
            ? existing.getIsBasedOn().getId() : null;
        if (!Objects.equals(currentTemplate, requestedTemplate)) {
          requireReadableBasedOnTemplate(context, requestedTemplate);
        }
      }
    }

    AtomicReference<Undo> undo = new AtomicReference<>();
    try {
      return describeUndo(updateArtifactThenGraph(context, resourceType, id, content, verbatim, expectedEtag,
          folderSession, folderServerOldResource, undo, detachBindings, allowBreakingUpdate), undo.get());
    } catch (CedarException e) {
      throw describeUndo(e, undo.get());
    }
  }

  /**
   * How an edit of a template may be written.
   *
   * @param refusal            the answer when the template's instances prevent the edit, or null
   * @param requireNoInstances whether the artifact server must refuse the edit if any instance references the template
   * @param etag               the revision the write must replace
   */
  private record TemplateUpdateGuard(@Nullable Response refusal, boolean requireNoInstances, @Nullable String etag) {
  }

  /**
   * Judges an edit of a template against its instances before it is written. The artifact server enforces what this
   * request cannot: that a template with no instances still has none when it is written, and an edit of a document
   * this server could not compare. It checks both together with the write.
   */
  private TemplateUpdateGuard templateUpdateGuard(CedarTemplateId templateId, ArtifactPreImage preImage, String content,
                                                  @Nullable String expectedEtag, FolderServiceSession folderSession) {
    String storedContent = preImage.content();
    JsonNode stored = storedContent == null ? MissingNode.getInstance() : readTreeOrMissing(storedContent);
    JsonNode proposed = readTreeOrMissing(content);
    String etag = preImage.etag();
    // The write itself answers a stale precondition or a body that is not an object.
    if (!(stored instanceof ObjectNode before) || !(proposed instanceof ObjectNode after) || etag == null
        || expectedEtag == null || RevisionPreconditionParser.parse(etag).revisions().stream()
            .noneMatch(RevisionPreconditionParser.parse(expectedEtag)::matches)) {
      return new TemplateUpdateGuard(null, true, expectedEtag);
    }
    TemplateUpdateComparison comparison;
    try {
      comparison = TemplateUpdateComparison.of(new JsonArtifactReader().readTemplateSchemaArtifact(before.deepCopy()),
          before, after);
    } catch (RuntimeException unreadable) {
      // The artifact server validates the body first, and says what is wrong with one that is not a template.
      return new TemplateUpdateGuard(null, !TemplateUpdateComparison.sameDefinition(before, after), etag);
    }
    if (comparison.unchanged()) {
      return new TemplateUpdateGuard(null, false, etag);
    }
    TemplateUpdateImpact.Dependents dependents = TemplateUpdateImpact.Dependents.of(folderSession, templateId);
    if (dependents.total() == 0) {
      return new TemplateUpdateGuard(null, true, etag);
    }
    TemplateUpdateImpact impact = TemplateUpdateImpact.assess(dependents, comparison, before, after, templateId,
        instanceSource());
    return new TemplateUpdateGuard(impact.canBeUpdated() ? null : impact.refusal(templateId), false, etag);
  }

  protected final TemplateUpdateImpact.InstanceSource instanceSource() {
    CedarRequestContext service = CedarRequestContextFactory.fromAdminUser(cedarConfig, dataServices.getNeoUserService());
    return new TemplateUpdateImpact.InstanceSource(cedarConfig, service, dataServices.getFolderServiceSession(service));
  }

  /**
   * Writes an edit to the artifact server and then to the graph, and puts the document back when the
   * graph update does not commit. {@code undo} receives what putting it back did, for the failure the
   * edit is answered with.
   */
  private Response updateArtifactThenGraph(CedarRequestContext context, CedarResourceType resourceType,
                                           CedarArtifactId id, String content, boolean verbatim,
                                           @Nullable String expectedEtag, FolderServiceSession folderSession,
                                           FolderServerArtifact folderServerOldResource,
                                           AtomicReference<Undo> undo, boolean detachBindings,
                                           boolean allowBreakingUpdate) throws CedarException {
    boolean artifactUpdated = false;
    boolean graphUpdated = false;
    boolean supersededWrite = false;
    ArtifactPreImage artifactPreImage = null;
    String replacementEtag = null;
    ArtifactRestoreJob restoreJob = null;
    try {
      String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, id);
      if (verbatim) {
        url += (url.contains("?") ? "&" : "?") + QP_VERBATIM + "=true";
      }

      ClassicHttpResponse currentArtifactResponse = new ArtifactServiceClient(cedarConfig).get(url, context);
      if (currentArtifactResponse.getCode() != HttpStatus.SC_OK) {
        ProxyUtil.proxyResponseHeaders(currentArtifactResponse, response);
        return generateStatusResponse(currentArtifactResponse);
      }
      artifactPreImage = new ArtifactPreImage(
          EntityUtils.toString(currentArtifactResponse.getEntity(), StandardCharsets.UTF_8),
          headerValue(currentArtifactResponse, HttpHeaders.ETAG));

      // Every verbatim write reaches the artifact server here. A verbatim write that changed the
      // lifecycle would leave the graph describing the old one, since nothing below projects it.
      if (resourceType.isVersioned() && verbatim) {
        Response lifecycleChange = verbatimLifecycleRefusal(JsonMapper.STRICT_MAPPER.readTree(artifactPreImage.content()),
            JsonMapper.STRICT_MAPPER.readTree(content));
        if (lifecycleChange != null) {
          return lifecycleChange;
        }
      }
      if (resourceType.isVersioned() && !verbatim) {
        JsonNode current = JsonMapper.STRICT_MAPPER.readTree(artifactPreImage.content());
        JsonNode requested = JsonMapper.STRICT_MAPPER.readTree(content);
        if ("bibo:published".equals(current.path("bibo:status").asText())) {
          return CedarResponse.badRequest().errorKey(CedarErrorKey.PUBLISHED_ARTIFACT_CAN_NOT_BE_CHANGED).build();
        }
        for (String property : List.of("pav:version", "bibo:status", "pav:previousVersion")) {
          if (!Objects.equals(current.path(property).asText(null), requested.path(property).asText(null))) {
            return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA)
                .message("Lifecycle metadata changed; reload the artifact before editing").build();
          }
        }
      }
      // Even a wildcard client precondition must not overwrite a link repair or publication
      // that lands after this request read the document used for its lifecycle check.
      if (resourceType.isVersioned() && "*".equals(expectedEtag)) expectedEtag = artifactPreImage.etag();
      // A verbatim write is an administrator's repair of the stored document, under a permission of its own.
      if (id instanceof CedarTemplateId templateId && !verbatim && !allowBreakingUpdate) {
        TemplateUpdateGuard guard = templateUpdateGuard(templateId, artifactPreImage, content, expectedEtag, folderSession);
        if (guard.refusal() != null) return guard.refusal();
        if (guard.requireNoInstances()) url += "/inclusion";
        expectedEtag = guard.etag();
      }
      ClassicHttpResponse templateProxyResponse = new ArtifactServiceClient(cedarConfig).put(bindingTarget(url, resourceType, content, detachBindings), context, content, expectedEtag);
      ProxyUtil.proxyResponseHeaders(templateProxyResponse, response);
      int statusCode = templateProxyResponse.getCode();
      if (statusCode != HttpConstants.CREATED && statusCode != HttpConstants.OK) {
        String templateProxyResponseContent = EntityUtils.toString(templateProxyResponse.getEntity(), StandardCharsets.UTF_8);
        if (id instanceof CedarTemplateId templateId && !verbatim
            && ArtifactServerRefusal.refusesForInstances(statusCode, templateProxyResponseContent)) {
          return new TemplateUpdateImpact(TemplateUpdateImpact.Dependents.of(folderSession, templateId), null, null)
              .refusalByArtifactServer(templateId, allowBreakingUpdate);
        }
        return CedarResponse.status(statusCode).entity(templateProxyResponseContent).build();
      }
      artifactUpdated = true;
      replacementEtag = headerValue(templateProxyResponse, HttpHeaders.ETAG);
      // Recorded before the graph update rather than after it fails: the window this closes is a
      // server that stops between the two writes, and in that window the thing that would do the
      // compensating is what died.
      restoreJob = artifactRestoreCompletionService == null ? null
          : artifactRestoreCompletionService().prepare(id, resourceType, artifactPreImage.content(),
              replacementEtag, verbatim);

      // artifact was updated
      HttpEntity templateEntity = templateProxyResponse.getEntity();
      if (templateEntity != null) {
        String templateEntityContent = EntityUtils.toString(templateEntity, StandardCharsets.UTF_8);
        JsonNode templateJsonNode = JsonMapper.STRICT_MAPPER.readTree(templateEntityContent);

        // The artifact server stores only documents that carry a name and a description.
        String newNameValue = ModelUtil.extractNameFromResource(resourceType, templateJsonNode).getValue();
        String newDescriptionValue = ModelUtil.extractDescriptionFromResource(resourceType, templateJsonNode).getValue();
        if (newNameValue == null || newDescriptionValue == null) {
          throw new IllegalStateException("The artifact server answered an update of " + id
              + " with a document that has no name or no description");
        }
        String newName = newNameValue.trim();
        String newDescription = newDescriptionValue.trim();
        String newIdentifierValue = ModelUtil.extractIdentifierFromResource(resourceType, templateJsonNode).getValue();
        String newIdentifier = newIdentifierValue == null ? "" : newIdentifierValue.trim();

        FolderServerArtifact resource = folderSession.findArtifactById(id);

        if (resource == null) {
          return CedarResponse.notFound()
              .id(id)
              .errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
              .message("The artifact can not be found by id")
              .build();
        }
        Map<NodeProperty, String> updateFields = new HashMap<>();
        updateFields.put(NodeProperty.DESCRIPTION, newDescription);
        updateFields.put(NodeProperty.NAME, newName);
        updateFields.put(NodeProperty.NAME_LOWER, newName.toLowerCase(Locale.ROOT));
        updateFields.put(NodeProperty.IDENTIFIER, newIdentifier);
        if (resourceType == CedarResourceType.INSTANCE) {
          // The template an instance is based on is graph state, not merely something the document
          // says: instance counts and the template's instance listing both read it from the node. A write that moves an instance to another template and leaves the node
          // naming the old one puts every one of those at odds with the stored document.
          CedarParameter isBasedOn = new CedarInPlaceParameter("isBasedOn",
              ModelUtil.extractIsBasedOnFromInstance(templateJsonNode).getValue());
          context.must(isBasedOn).be(NonEmpty);
          updateFields.put(NodeProperty.IS_BASED_ON, presentValue(isBasedOn));
        }
        String sourceHash = context.getSourceHashHeader();
        if (sourceHash != null) {
          updateFields.put(NodeProperty.SOURCE_HASH, sourceHash);
        }
        // The document path skips stamping for verbatim writes. The graph must do the same:
        // listings, details and search display these fields, not the stored JSON's provenance.
        // An ordinary write is stamped by the artifact server, and the node takes that stamp too.
        var modificationProvenance = verbatim
            ? org.metadatacenter.server.ArtifactModificationProvenance.fromDocument(templateJsonNode)
            : stampedModificationProvenance(templateJsonNode);
        FolderServerArtifact updatedResource;
        if (restoreJob == null) {
          updatedResource = folderSession.updateArtifactById(id, resource.getType(), updateFields,
              null, templateEntityContent, modificationProvenance).resource();
        } else {
          var graphResult = folderSession.updateArtifactById(id, resource.getType(), updateFields,
              restoreJob.jobId(), templateEntityContent, modificationProvenance);
          if (graphResult.outcome() == ArtifactGraphUpdateResult.Outcome.SUPERSEDED) {
            supersededWrite = true;
            // The artifact write succeeded before its successor. Do not restore it or project
            // its stale graph fields over the successor's state.
            resource.setName(newName);
            resource.setDescription(newDescription);
            resource.setIdentifier(newIdentifier);
            if (resource instanceof org.metadatacenter.model.folderserver.basic.FolderServerInstanceArtifact instance) {
              // An instance's update fields always name the template it is based on.
              String isBasedOnId = updateFields.get(NodeProperty.IS_BASED_ON);
              if (isBasedOnId == null) {
                throw new IllegalStateException("The update of the instance " + id + " names no template");
              }
              instance.setIsBasedOn(org.metadatacenter.id.CedarTemplateId.build(isBasedOnId));
            }
            return Response.ok().entity(resource).build();
          }
          if (graphResult.outcome() != ArtifactGraphUpdateResult.Outcome.UPDATED) {
            return unrecordedWriteResponse(resourceType, graphResult.outcome());
          }
          updatedResource = graphResult.resource();
        }
        if (updatedResource == null) {
          return CedarResponse.internalServerError()
              .errorKey(notUpdatedKey(resourceType))
              .message("The graph did not record this write, because the artifact's node could not be updated.")
              .build();
        } else {
          graphUpdated = true;
          // Both primary stores now describe the replacement. Logging before the graph write would
          // leave a false successful-write trail when the artifact compensation below restores it.
          logPrivilegedWrite(context, id, folderServerOldResource, verbatim, content);
          completeArtifactProjection(id, context);
          return Response.ok().entity(updatedResource).build();
        }
      } else {
        return Response.ok().build();
      }

    } catch (CedarException e) {
      // As on the create path: an already-classified CedarException (from the graph, index or
      // instance-propagation helpers below) carries its own status. Wrapping it in a
      // CedarProcessingException would report it as a 500. Rethrow it unchanged.
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    } finally {
      if (artifactUpdated && !graphUpdated && !supersededWrite && restoreJob != null) {
        undo.set(undoOf(artifactRestoreCompletionService().restoreNow(restoreJob, context), replacementEtag));
      } else if (artifactUpdated && !graphUpdated && !supersededWrite) {
        undo.set(undoOf(restoreArtifactAfterFailedGraphUpdate(context, resourceType, id, artifactPreImage,
            replacementEtag, verbatim), replacementEtag));
      }
      if (restoreJob != null && !graphUpdated) artifactRestoreCompletionService().forgetOutcome(restoreJob);
    }
  }

  protected record ArtifactPreImage(@Nullable String content, @Nullable String etag) {
  }

  protected static @Nullable String headerValue(ClassicHttpResponse response, String name) {
    return Arrays.stream(response.getHeaders())
        .filter(header -> name.equalsIgnoreCase(header.getName()))
        .map(header -> header.getValue())
        .findFirst()
        .orElse(null);
  }

  /**
   * Restores the artifact document when its corresponding graph update did not commit.
   *
   * <p>The rollback is conditional on the ETag returned by the successful replacement. If another
   * writer changes the document before compensation runs, the artifact server refuses this PUT and
   * their newer content is preserved.
   *
   * <p>This attempt is made in the request because that is the fastest the two stores can be
   * brought back into agreement. It is no longer the only attempt: the caller records a durable
   * restore first, so a failure here -- or a process that stops before reaching here -- leaves a job
   * that {@code ArtifactRestoreCompletionService} carries on retrying. The original graph failure
   * remains the response either way.
   *
   * @return what became of the document, for the failure the write is answered with
   */
  protected RestoreOutcome restoreArtifactAfterFailedGraphUpdate(CedarRequestContext context,
                                                                 CedarResourceType resourceType,
                                                                 CedarArtifactId artifactId, @Nullable ArtifactPreImage preImage,
                                                                 @Nullable String replacementEtag, boolean verbatim) {
    RestoreOutcome notPutBack = new RestoreOutcome(RestoreOutcome.State.NOT_PUT_BACK, null);
    String preImageContent = preImage == null ? null : preImage.content();
    if (preImageContent == null || replacementEtag == null || replacementEtag.isBlank()) {
      log.error("Failed graph update left {} changed on the artifact server: conditional rollback is unavailable",
          artifactId);
      return notPutBack;
    }
    try {
      String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, artifactId);
      if (verbatim) {
        url += (url.contains("?") ? "&" : "?") + QP_VERBATIM + "=true";
      }
      if (SchemaBindingWrite.schema(resourceType)) {
        url = ValueConstraintCopy.withRestoredBindings(url);
      }
      ClassicHttpResponse rollbackResponse =
          new ArtifactServiceClient(cedarConfig).put(url, context, preImageContent, replacementEtag);
      int status = rollbackResponse.getCode();
      String body = rollbackResponse.getEntity() == null ? null
          : EntityUtils.toString(rollbackResponse.getEntity(), StandardCharsets.UTF_8);
      if (ArtifactServerRefusal.refusesForInstances(status, body)) {
        // A 412 that names instances is not a later write. The rollback would give the template other
        // children, which the instances now referencing it forbid, so the failed update's content stays.
        log.error("Failed graph update left {} changed on the artifact server: instances now reference it, and the"
            + " artifact server refuses to put back its earlier children", artifactId);
      } else if (status == HttpStatus.SC_PRECONDITION_FAILED) {
        // Another writer has replaced the document since. Their content is newer than this
        // pre-image, so there is nothing left to put back and nothing for the relay to retry.
        log.warn("Failed graph update left {} changed on the artifact server, and a later write has"
            + " since replaced it: the newer content stands", artifactId);
      } else if (status != HttpConstants.CREATED && status != HttpConstants.OK) {
        log.error("Failed graph update left {} changed on the artifact server: conditional rollback answered {}",
            artifactId, status);
      }
      return RestoreOutcome.answered(status, headerValue(rollbackResponse, HttpHeaders.ETAG), body, false);
    } catch (Exception e) {
      log.error("Failed graph update left {} changed on the artifact server: conditional rollback failed",
          artifactId, e);
      return notPutBack;
    }
  }

  /**
   * What undoing a write left the artifact as, for the failure the write is answered with.
   *
   * @param description a sentence saying what became of the write, or null where the failure's own
   *                    message says it already
   * @param etag        the artifact's ETag after the undo, or null where that is not known
   */
  protected record Undo(@Nullable String description, @Nullable String etag) {
  }

  /**
   * The undo a put-back amounts to. A document that still holds the write keeps the write's ETag, which
   * stays current unless a put-back is still to come. A document the put-back did not settle, because a
   * later write replaced it or because the relay still has to put it back, has no ETag this request knows.
   */
  protected static Undo undoOf(RestoreOutcome outcome, @Nullable String writeEtag) {
    return switch (outcome.state()) {
      case PUT_BACK -> new Undo("The write was undone, and the artifact's document was put back as it was before "
          + "this request.", outcome.etag());
      case OVERTAKEN -> new Undo("A later write has replaced the artifact's document since, so this write no "
          + "longer stands.", null);
      case RECORDED -> new Undo("The artifact's document still holds this write. Putting it back is recorded and "
          + "will be retried.", null);
      case PARKED -> new Undo("The artifact's document still holds this write, because the artifact server refused "
          + "to put it back. The refusal is recorded for a person to resolve.", writeEtag);
      case SETTLED -> new Undo(null, null);
      case NOT_PUT_BACK -> new Undo("The artifact's document still holds this write, and putting it back failed.",
          writeEtag);
    };
  }

  /**
   * Makes the failure answered for a write that was undone describe the artifact as the undo left it.
   *
   * <p>The calls a write makes copy the artifact server's ETag and Location onto the response as they go,
   * and after an undo both name state that no longer exists. The ETag the undo left replaces them, or
   * none does where it is not known, and the failure's message says what became of the write. A body that
   * is not a JSON object keeps its text, since there is no message in it to add to.
   */
  protected Response describeUndo(Response failure, @Nullable Undo undo) {
    if (undo == null) {
      return failure;
    }
    relabelAfterUndo(undo);
    if (undo.description() == null) {
      return failure;
    }
    Object entity = failure.getEntity();
    if (entity instanceof org.metadatacenter.util.http.CedarError error) {
      error.message = withSentence(error.message, undo.description());
      return failure;
    }
    String text;
    try {
      text = entity instanceof String string ? string
          : entity instanceof java.io.InputStream stream ? new String(stream.readAllBytes(), StandardCharsets.UTF_8)
          : entity instanceof ObjectNode node ? node.toString() : null;
    } catch (IOException unreadable) {
      return failure;
    }
    if (text == null) {
      return failure;
    }
    ObjectNode body;
    try {
      body = JsonMapper.STRICT_MAPPER.readTree(text) instanceof ObjectNode parsed ? parsed : null;
    } catch (IOException notJson) {
      body = null;
    }
    if (body == null) {
      // A stream read here cannot be read again, so the answer carries the text read from it.
      return Response.fromResponse(failure).entity(text).build();
    }
    body.put("message", withSentence(body.path("message").asText(null), undo.description()));
    return Response.fromResponse(failure).entity(body.toString()).type(MediaType.APPLICATION_JSON).build();
  }

  /**
   * The undo of a create whose document was stored and never registered, once its cleanup has run. The
   * cleanup removes the document but reports nothing, so the identity is read again to learn whether it
   * did. The removed document has no ETag, and one still waiting for removal is not an artifact anyone can
   * write, so the answer carries none either way.
   *
   * @param storedId the identity the document was stored at, or null when the create's answer did not
   *                 say
   */
  protected Undo undoOfUnregisteredCreate(CedarRequestContext context, CedarResourceType resourceType,
                                          @Nullable String storedId) {
    if (storedId != null) {
      String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType,
          artifactId(storedId, resourceType));
      try (ClassicHttpResponse stored = new ArtifactServiceClient(cedarConfig).get(url, context)) {
        EntityUtils.consume(stored.getEntity());
        if (stored.getCode() == HttpStatus.SC_NOT_FOUND) {
          return new Undo("The document this request stored was removed, so nothing was created.", null);
        }
        if (stored.getCode() == HttpStatus.SC_OK) {
          return new Undo("The document this request stored has not been removed yet. Its removal is recorded.",
              null);
        }
      } catch (Exception unreadable) {
        log.warn("The document {} of a failed create could not be read after its cleanup", storedId, unreadable);
      }
    }
    return new Undo("Whether the document this request stored was removed is not known. Its removal is recorded.",
        null);
  }

  /** Makes a thrown failure describe the undo, as {@link #describeUndo(Response, Undo)} does an answered one. */
  protected CedarException describeUndo(CedarException failure, @Nullable Undo undo) {
    if (undo == null) {
      return failure;
    }
    relabelAfterUndo(undo);
    if (undo.description() != null) {
      failure.getErrorPack().message(withSentence(failure.getErrorPack().getMessage(), undo.description()));
    }
    return failure;
  }

  private void relabelAfterUndo(Undo undo) {
    response.setHeader(HttpHeaders.LOCATION, null);
    response.setHeader(HttpHeaders.ETAG, undo.etag());
  }

  private static String withSentence(@Nullable String message, String sentence) {
    if (message == null || message.isBlank()) {
      return sentence;
    }
    String trimmed = message.trim();
    return trimmed + (trimmed.endsWith(".") || trimmed.endsWith("!") ? " " : ". ") + sentence;
  }

  /**
   * The failure answered when the graph does not record a write because its restore record says the
   * document was put back first, or because the record is gone with nothing saying what became of it.
   */
  private static Response unrecordedWriteResponse(CedarResourceType resourceType, ArtifactGraphUpdateResult.Outcome outcome) {
    String message = outcome == ArtifactGraphUpdateResult.Outcome.RESTORED
        ? "The artifact's document was put back before the graph recorded this write, so the write did not take "
            + "effect."
        : "The graph did not record this write, and its restore record is gone with nothing saying what became of "
            + "it. Whether the artifact's document still holds the write is not known, so read the artifact before "
            + "writing it again.";
    return CedarResponse.internalServerError().errorKey(notUpdatedKey(resourceType)).message(message).build();
  }

  private static @Nullable CedarErrorKey notUpdatedKey(CedarResourceType resourceType) {
    return switch (resourceType) {
      case TEMPLATE -> CedarErrorKey.TEMPLATE_NOT_UPDATED;
      case ELEMENT -> CedarErrorKey.TEMPLATE_ELEMENT_NOT_UPDATED;
      case FIELD -> CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED;
      case INSTANCE -> CedarErrorKey.TEMPLATE_INSTANCE_NOT_UPDATED;
      case VALUE_CONSTRAINT -> CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED;
      default -> null;
    };
  }

  /**
   * The refusal of a DOI annotation on an artifact whose type has no DOI, or null when there is none to
   * refuse. A DOI is minted for a template or an instance, and the graph records one only for those. An
   * element or a field that carried the annotation would claim a DOI that nothing else knows of, so the
   * annotation is refused whatever it holds.
   */
  protected static @Nullable Response unsupportedDoiRefusal(String content, CedarResourceType resourceType)
      throws CedarProcessingException {
    if (resourceType.supportsDOI()) {
      return null;
    }
    JsonNode annotations;
    try {
      annotations = JsonMapper.STRICT_MAPPER.readTree(content).path(ModelNodeNames.ANNOTATIONS);
    } catch (IOException e) {
      throw new CedarProcessingException(e);
    }
    if (!annotations.isObject() || !annotations.has(ModelNodeNames.DATACITE_DOI_URI)) {
      return null;
    }
    return CedarResponse.badRequest()
        .message("The doi is not supported by the given resource type")
        .errorKey(CedarErrorKey.DOI_NOT_SUPPORTED_BY_RESOURCE_TYPE)
        .parameter("resourceType", resourceType)
        .build();
  }

  private static final java.util.regex.Pattern SHORT_VERSION = java.util.regex.Pattern.compile("\\d+(\\.\\d+){0,2}");

  /**
   * The refusal of a verbatim write that changes the stored document's version, publication status or
   * predecessor, or null when it changes none of them.
   *
   * <p>The graph holds these as well as the document, and only the lifecycle commands move them in both.
   * A verbatim write projects none of them into the graph, so one that changed them in the document left
   * the two stores disagreeing. Two repairs the repair tool makes rewrite how a value is spelled rather
   * than what it says, and pass. One writes a short numeric version in full, as 1 is 1.0.0. The other
   * drops a predecessor that names no artifact.
   */
  private static @Nullable Response verbatimLifecycleRefusal(JsonNode stored, JsonNode requested) {
    for (String key : List.of(ModelNodeNames.PAV_VERSION, ModelNodeNames.BIBO_STATUS,
        ModelNodeNames.PAV_PREVIOUS_VERSION)) {
      JsonNode before = stated(stored.path(key));
      JsonNode after = stated(requested.path(key));
      if (Objects.equals(before, after) || respelled(key, before, after)) {
        continue;
      }
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.VERBATIM_WRITE_REFUSED)
          .message("A verbatim write may not change " + key + ". Version, publication status and predecessor "
              + "change only through the lifecycle commands, which keep the graph in step with the document.")
          .parameter("key", key)
          .parameter("stored", before == null ? null : before.isTextual() ? before.textValue() : before.toString())
          .parameter("requested", after == null ? null : after.isTextual() ? after.textValue() : after.toString())
          .build();
    }
    return null;
  }

  private static @Nullable JsonNode stated(JsonNode value) {
    return value == null || value.isMissingNode() || value.isNull() ? null : value;
  }

  private static boolean respelled(String key, @Nullable JsonNode before, @Nullable JsonNode after) {
    if (key.equals(ModelNodeNames.PAV_VERSION)) {
      if (before == null || after == null || !before.isTextual() || !after.isTextual()) {
        return false;
      }
      String full = fullVersion(before.textValue());
      return full != null && full.equals(fullVersion(after.textValue()));
    }
    if (key.equals(ModelNodeNames.PAV_PREVIOUS_VERSION)) {
      return before != null && after == null && before.isTextual() && !isAbsoluteIri(before.textValue());
    }
    return false;
  }

  /** The three-part version a numeric version of up to three parts means, or null for anything else. */
  private static @Nullable String fullVersion(String version) {
    if (version == null || !SHORT_VERSION.matcher(version).matches()) {
      return null;
    }
    List<String> parts = new java.util.ArrayList<>();
    for (String part : version.split("\\.")) {
      parts.add(new java.math.BigInteger(part).toString());
    }
    while (parts.size() < 3) {
      parts.add("0");
    }
    return String.join(".", parts);
  }

  private static boolean isAbsoluteIri(String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    try {
      return new URI(value.trim()).isAbsolute();
    } catch (java.net.URISyntaxException e) {
      return false;
    }
  }

  private static @Nullable String emptyToNull(@Nullable String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  /**
   * Records a write that the ordinary permissions would not allow, or that states its own provenance.
   * <p>
   * Provenance names the caller as the last modifier, but it cannot say that an owner was overridden, and
   * on a verbatim write it says whatever the request said -- so neither fact survives anywhere else. There
   * is no audit facility, so a log line is the only trace a repair over other people's artifacts leaves.
   */
  private void logPrivilegedWrite(CedarRequestContext context, CedarArtifactId id, FolderServerArtifact artifact,
                                  boolean verbatim, @Nullable String content) {
    CedarUser user = context.requireCedarUser();
    boolean override = user.has(CedarPermission.WRITE_NOT_WRITABLE_NODE);
    if (!override && !verbatim) {
      return;
    }
    try {
      ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(context);
      boolean owned = permissionSession.userIsOwnerOfResource(id);
      if (verbatim) {
        log.warn("Verbatim write: user {} replaced {} ('{}'), owned by {}, stating oslc:modifiedBy {}",
            user.getId(), id, artifact.getName(), artifact.getOwnedBy(),
            statedModifiedBy(content));
      } else if (!owned) {
        log.warn("Privileged write: user {} updated {} ('{}'), owned by {}, using {}",
            user.getId(), id, artifact.getName(), artifact.getOwnedBy(),
            CedarPermission.WRITE_NOT_WRITABLE_NODE.getPermissionName());
      }
    } catch (RuntimeException e) {
      // The write itself must not fail because the trail could not be written.
      log.warn("Privileged write: user {} updated {}; the owner could not be resolved",
          user.getId(), id, e);
    }
  }

  /** The oslc:modifiedBy the request states, which on a verbatim write is what gets stored. */
  private static @Nullable String statedModifiedBy(@Nullable String content) {
    try {
      JsonNode stated = JsonMapper.STRICT_MAPPER.readTree(content).get(ModelNodeNames.OSLC_MODIFIED_BY);
      return stated == null || !stated.isTextual() ? "nothing" : stated.textValue();
    } catch (Exception e) {
      return "unreadable";
    }
  }

  protected void completeArtifactProjection(CedarArtifactId id, CedarRequestContext context) {
    if (versionProjectionService != null) versionProjectionService.complete(id.getId(), nodeIndexingService(), context);
  }

  /**
   * The modifier and time the artifact server stamped on the document it stored, for the graph node to
   * carry. A node that read the clock again stood a second ahead of its document whenever the two
   * readings fell either side of a second. Null where the stored document does not state both, so the
   * node stamps its own as before.
   */
  protected static org.metadatacenter.server.@Nullable ArtifactModificationProvenance stampedModificationProvenance(@Nullable Object stored) {
    if (!(stored instanceof JsonNode document)) return null;
    try {
      var stated = org.metadatacenter.server.ArtifactModificationProvenance.fromDocument(document);
      return stated.modifiedBy() == null || stated.modifiedOn() == null ? null : stated;
    } catch (RuntimeException unreadable) {
      return null;
    }
  }

  /** The document an artifact-server write answered with, or null where it sent none or none readable. */
  protected static @Nullable JsonNode storedDocument(ClassicHttpResponse artifactResponse) {
    HttpEntity entity = artifactResponse == null ? null : artifactResponse.getEntity();
    if (entity == null) return null;
    try {
      return JsonMapper.STRICT_MAPPER.readTree(EntityUtils.toString(entity, StandardCharsets.UTF_8));
    } catch (Exception unreadable) {
      return null;
    }
  }

  /** Inclusion propagation uses the same content-to-graph fence and durable follow-up as a save. */
  protected void applyArtifactUpdateSideEffects(CedarRequestContext context, CedarTypedSchemaArtifactId id, JsonNode newContent,
                                               String preImage, String replacementEtag) throws CedarProcessingException {
    applyArtifactUpdateSideEffects(context, id, newContent, preImage, replacementEtag, null);
  }

  /** As above, with the node carrying the modification the artifact server stamped on {@code stored}. */
  protected void applyArtifactUpdateSideEffects(CedarRequestContext context, CedarTypedSchemaArtifactId id, JsonNode newContent,
                                               @Nullable String preImage, String replacementEtag, @Nullable Object stored)
      throws CedarProcessingException {
    var restore = artifactRestoreCompletionService == null ? null
        : artifactRestoreCompletionService().prepare(id, id.getType(), preImage, replacementEtag, false);
    boolean committed = false;
    boolean superseded = false;
    try {
      var folderSession = dataServices.getFolderServiceSession(context);
      var result = folderSession.updateArtifactById(id, id.getType(), Map.of(),
          restore == null ? null : restore.jobId(), newContent.toString(), stampedModificationProvenance(stored));
      superseded = result.outcome() == ArtifactGraphUpdateResult.Outcome.SUPERSEDED;
      if (superseded) return;
      if (result.resource() == null) throw new CedarProcessingException("The propagated artifact could not be updated in the graph");
      committed = true;
      logPrivilegedWrite(context, id, result.resource(), false, null);
      completeArtifactProjection(id, context);
    } finally {
      if (!committed && !superseded) {
        if (restore != null) artifactRestoreCompletionService().restoreNow(restore, context);
        else restoreArtifactAfterFailedGraphUpdate(context, id.getType(), id,
            new ArtifactPreImage(preImage, null), replacementEtag, false);
      }
      if (restore != null && !committed) artifactRestoreCompletionService().forgetOutcome(restore);
    }
  }

  protected Response executeArtifactDelete(CedarRequestContext c, CedarResourceType resourceType, CedarArtifactId id) throws CedarException {
    return executeArtifactDelete(c, resourceType, id, c.getIfMatchHeader());
  }

  protected Response executeArtifactDelete(CedarRequestContext c, CedarResourceType resourceType, CedarArtifactId id, @Nullable String ifMatch) throws CedarException {
    // Check delete preconditions
    userMustHaveCapabilityOnArtifact(c, id, ResourceCapability.DELETE_RESOURCE);
    if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
      return CedarResponse.preconditionRequired()
          .id(id.getId())
          .errorKey(CedarErrorKey.ARTIFACT_PRECONDITION_REQUIRED)
          .message("Deleting an artifact requires the ETag returned by GET in If-Match")
          .build();
    }
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    // Deliberately NOT blocking deletion of a published artifact. Commit 3f26ee7 (2021, "Allow users
    // to delete published resources") disabled this guard on purpose, and that decision stands: making
    // published artifacts un-deletable strands them and their folders with no cleanup path. The user
    // guide no longer claims a published artifact is permanent, and the backend runbook records this
    // under "Artifact write and diagnostic contracts". The re-publish guard is separate and IS
    // enforced (see CommandVersionResource).

    // Resolve the content-store validator before recording the saga. In particular, turn wildcard
    // deletion into a concrete revision so a delayed retry can never delete a newly recreated object.
    String url = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, id);
    String artifactEtag = null;
    boolean artifactAlreadyDeleted = false;
    try {
      try (ClassicHttpResponse current = new ArtifactServiceClient(cedarConfig).get(url, c)) {
        int status = current.getCode();
        if (status == HttpStatus.SC_OK) {
          artifactEtag = headerValue(current, HttpHeaders.ETAG);
          EntityUtils.consume(current.getEntity());
          if (artifactEtag == null || artifactEtag.isBlank()) {
            return CedarResponse.badGateway().id(id)
                .message("Artifact service returned an artifact without an ETag before deletion")
                .build();
          }
          RevisionPrecondition currentRevision = RevisionPreconditionParser.parse(artifactEtag);
          if (currentRevision.revisions().size() != 1) {
            return CedarResponse.badGateway().id(id)
                .message("Artifact service returned an invalid ETag before deletion")
                .build();
          }
          long revision = currentRevision.revisions().iterator().next();
          if (!RevisionPreconditionParser.parse(ifMatch).matches(revision)) {
            return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
                .id(id)
                .errorKey(CedarErrorKey.ARTIFACT_HAS_MOVED_ON)
                .message("The artifact has been updated since it was read")
                .parameter("currentETag", artifactEtag)
                .build();
          }
        } else if (status == HttpStatus.SC_NOT_FOUND) {
          EntityUtils.consume(current.getEntity());
          artifactAlreadyDeleted = true;
          artifactEtag = ifMatch;
        } else {
          return generateStatusResponse(current);
        }
      }
    } catch (CedarException e) {
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }

    var affectedVersionIds = relatedVersionIds(id.getId());
    ArtifactDeletionJob deletion = artifactDeletionCompletionService().prepareIfPresent(
        id, folderSession, artifactEtag, artifactAlreadyDeleted);
    if (deletion == null) {
      return CedarResponse.notFound()
          .id(id)
          .errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
          .message("The artifact was not found")
          .build();
    }

    if (!artifactAlreadyDeleted) {
      try {
        try (ClassicHttpResponse proxyResponse = new ArtifactServiceClient(cedarConfig)
            .delete(url, c, deletion.artifactEtag(), deletion.deleteTimeout())) {
          int statusCode = proxyResponse.getCode();
          if (statusCode >= 500) {
            // The artifact server may or may not have deleted the document, and the recorded deletion
            // stays for the relay, which sends it again until it is answered. The deletion will
            // complete, so it is accepted rather than reported as a failure.
            log.warn("The artifact server answered the deletion of {} with {}; the relay completes it", id, statusCode);
            return deletionAccepted(id, "artifact");
          }
          ProxyUtil.proxyResponseHeaders(proxyResponse, response);
          if (statusCode != HttpStatus.SC_NO_CONTENT && statusCode != HttpStatus.SC_NOT_FOUND) {
            if (statusCode >= 400 && statusCode < 500) {
              // A refused request is not permission for a background retry after its blocker disappears.
              artifactDeletionCompletionService().abandon(deletion);
            }
            return generateStatusResponse(proxyResponse);
          }
          EntityUtils.consume(proxyResponse.getEntity());
        }
      } catch (CedarDependencyUnavailableException unanswered) {
        log.warn("The deletion of {} received no answer; the relay completes it", id, unanswered);
        return deletionAccepted(id, "artifact");
      } catch (IOException e) {
        throw new CedarProcessingException(e);
      }
      artifactDeletionCompletionService().markArtifactDeleted(deletion);
    } else {
      log.warn("Artifact not found on artifact server; resuming durable graph deletion. Id:{}", id);
    }

    boolean completed;
    try {
      completed = artifactDeletionCompletionService().completeIfPending(deletion, c);
    } catch (CedarProcessingException e) {
      log.error("Artifact {} was removed from the content store; durable cleanup remains pending", id, e);
      return deletionAccepted(id, "cleanup");
    } finally {
      // The surviving versions' index documents depend on the graph alone. A cleanup step that fails
      // must not leave search describing them as they stood before the deletion until the background
      // relay catches up.
      completeVersionProjections(c, affectedVersionIds);
    }

    if (!completed) {
      return CedarResponse.notFound()
          .id(id)
          .errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
          .message("The artifact was not found")
          .build();
    }

    return Response.noContent().build();
  }

  /**
   * The answer to a deletion that is recorded and will be completed without the caller: 202, with a body
   * that says so. {@code pending} is "artifact" when the artifact server has not confirmed that the
   * document is gone, and "cleanup" when the document is gone and its removal from the workspace graph or
   * the search index is still to finish.
   */
  private static Response deletionAccepted(CedarArtifactId id, String pending) {
    Map<String, Object> body = new java.util.LinkedHashMap<>();
    body.put("@id", id.getId());
    body.put("pending", pending);
    body.put("message", pending.equals("artifact")
        ? "The artifact server did not confirm the deletion. It is recorded, and it will be completed."
        : "The artifact's document is deleted. Removing it from the workspace and the search index is recorded, "
            + "and it will be completed.");
    return Response.accepted().type(MediaType.APPLICATION_JSON).entity(body).build();
  }

  // The permission reader reports "no access" for a node that does not exist, so on a denial the
  // existence check must run first: a missing node is 404, a present-but-denied node is 403. The
  // category helpers below follow the same order.

  protected void userMustHaveCapabilityOnFolder(CedarRequestContext context, CedarFolderId folderId,
                                                ResourceCapability capability) throws CedarException {
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(context);
    if (!permissionSession.userHasCapability(folderId, capability)) {
      folderMustExist(context, folderId);
      throw new CedarPermissionException("You do not have the required capability on the folder")
          .errorKey(capability == ResourceCapability.READ_RESOURCE
              ? CedarErrorKey.NO_READ_ACCESS_TO_FOLDER : CedarErrorKey.NO_WRITE_ACCESS_TO_FOLDER)
          .parameter("requiredCapability", capability)
          .parameter("folderId", folderId);
    }
  }

  protected void userMustHaveCapabilityOnArtifact(CedarRequestContext context, CedarArtifactId artifactId,
                                                  ResourceCapability capability) throws CedarException {
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(context);
    if (!permissionSession.userHasCapability(artifactId, capability)) {
      artifactMustExist(context, artifactId);
      throw new CedarPermissionException("You do not have the required capability on the artifact")
          .errorKey(capability == ResourceCapability.READ_RESOURCE
              ? CedarErrorKey.NO_READ_ACCESS_TO_ARTIFACT : CedarErrorKey.NO_WRITE_ACCESS_TO_ARTIFACT)
          .parameter("requiredCapability", capability)
          .parameter("resourceId", artifactId);
    }
  }

  protected FileSystemResource userMustHaveCapabilityOnFilesystemResource(CedarRequestContext context,
                                                                           CedarFilesystemResourceId resourceId,
                                                                           ResourceCapability capability) throws CedarException {
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(context);
    if (!permissionSession.userHasCapability(resourceId, capability)) {
      if (resourceId instanceof CedarFolderId) {
        folderMustExist(context, resourceId.asFolderId());
      } else {
        artifactMustExist(context, resourceId.asArtifactId());
      }
      throw new CedarPermissionException("You do not have the required capability on the resource")
          .errorKey(capability == ResourceCapability.READ_RESOURCE
              ? CedarErrorKey.NO_READ_ACCESS_TO_RESOURCE : CedarErrorKey.NO_WRITE_ACCESS_TO_RESOURCE)
          .parameter("requiredCapability", capability)
          .parameter("resourceId", resourceId);
    }
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(context);
    return resourceId instanceof CedarFolderId
        ? folderSession.findFolderById(resourceId.asFolderId())
        : folderSession.findArtifactById(resourceId.asArtifactId());
  }

  private void folderMustExist(CedarRequestContext context, CedarFolderId folderId) throws CedarException {
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(context);
    if (folderSession.findFolderById(folderId) == null) {
      throw new CedarObjectNotFoundException("Folder not found by id")
          .errorKey(CedarErrorKey.FOLDER_NOT_FOUND)
          .parameter("folderId", folderId);
    }
  }

  private void artifactMustExist(CedarRequestContext context, CedarArtifactId artifactId) throws CedarException {
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(context);
    if (folderSession.findArtifactById(artifactId) == null) {
      throw new CedarObjectNotFoundException("Artifact not found by id")
          .errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
          .parameter("resourceId", artifactId);
    }
  }

  protected Response generateResourcePermissionsResponse(CedarRequestContext c, CedarFilesystemResourceId resourceId) throws CedarException {
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);

    FileSystemResource node = folderSession.findResourceById(resourceId);
    if (node == null) {
      return CedarResponse.notFound()
          .errorKey(CedarErrorKey.NODE_NOT_FOUND)
          .message("Node not found")
          .parameter("id", resourceId)
          .build();
    }

    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);

    userMustHaveCapability(permissionSession, resourceId, ResourceCapability.READ_RESOURCE);

    VersionedResourcePermissions permissions = permissionSession.getVersionedResourcePermissions(resourceId);
    return Response.ok()
        .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(permissions.revision()))
        .entity(permissions.content()).build();
  }

  protected Response updateResourcePermissions(CedarRequestContext c, CedarFilesystemResourceId resourceId) throws CedarException {

    c.must(c.request().getRequestBody()).be(NonEmpty);

    // A body the endpoint cannot read as the permissions request is the caller's to fix. Reading it
    // here logged the failure and carried on with a null request, which reached the update.
    ResourcePermissionsRequest permissionsRequest =
        c.request().getRequestBody().convert(ResourcePermissionsRequest.class);
    // The request starts both lists empty, so a body that left one out read as one removing every
    // grant of that kind: {} cleared the resource's sharing, and a body naming only its users
    // cleared its groups. A permissions document replaces both, so it states both, even when one is
    // empty.
    JsonNode permissionsBody = c.request().getRequestBody().requireJson();
    if (!permissionsBody.has("userPermissions") || !permissionsBody.has("groupPermissions")) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("A permissions document names both its user grants and its group grants")
          .build();
    }

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);

    FileSystemResource node = folderSession.findResourceById(resourceId);
    if (node == null) {
      return CedarResponse.notFound()
          .id(resourceId)
          .errorKey(CedarErrorKey.NODE_NOT_FOUND)
          .message("The resource can not be found by id")
          .build();
    } else {
      // Evaluate authority before the HTTP precondition. A caller who cannot change this ACL must
      // receive the same 403 whether or not they guessed that the endpoint uses ETags.
      if (!permissionSession.userHasCapability(resourceId, ResourceCapability.MANAGE_GRANTS)) {
        throw new CedarPermissionException("You may not change grants on the resource")
            .errorKey(CedarErrorKey.NO_WRITE_ACCESS_TO_RESOURCE)
            .parameter("requiredCapability", ResourceCapability.MANAGE_GRANTS)
            .parameter("resourceId", resourceId.getId());
      }
      String ifMatch = c.getIfMatchHeader();
      if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
        return CedarResponse.preconditionRequired()
            .id(resourceId)
            .message("Replacing resource permissions requires the ETag returned by GET in If-Match")
            .build();
      }

      BackendCallResult<VersionedResourcePermissions> backendCallResult;
      try {
        // The search event commits in the change's own transaction, so the index is never left
        // holding the old permissions of a change that committed without its event.
        backendCallResult = permissionSession.updateResourcePermissions(resourceId, permissionsRequest,
            RevisionPreconditionParser.parse(ifMatch), searchPermissionEnqueueService().permissionsChangedEvent(
                resourceId, node.getType() == CedarResourceType.FOLDER));
      } catch (RevisionConflictException e) {
        return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
            .id(resourceId)
            .message("The resource permissions have been updated since they were read")
            .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
            .build();
      }
      if (backendCallResult.isError()) {
        throw new CedarBackendException(backendCallResult);
      }

      VersionedResourcePermissions permissions = payloadOf(backendCallResult);
      return Response.ok()
          .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(permissions.revision()))
          .entity(permissions.content()).build();
    }
  }

  /**
   * The document to commit with the registration of a new artifact, from which its projection records the
   * artifacts it includes. Only templates and elements include any.
   */
  protected static @Nullable String inclusionContent(CedarResourceType resourceType, String document) {
    return resourceType == CedarResourceType.TEMPLATE || resourceType == CedarResourceType.ELEMENT ? document : null;
  }

  /**
   * The event that brings a folder's search document up to date, to commit with a change to the folder.
   * The worker applies it, so a folder is found under its current name even if the index was unreachable
   * while the request ran.
   */
  protected static GraphWrite folderChangedEvent(CedarFolderId id) {
    return searchPermissionEnqueueService().permissionsChangedEvent(id, false);
  }

  /**
   * The event a change of a folder's openness requires. Whether OpenView serves a resource depends on every folder
   * above it, so this one projects the folder and everything beneath it, where {@link #folderChangedEvent} projects
   * the folder alone.
   */
  protected static GraphWrite folderOpenStateChangedEvent(CedarFolderId id) {
    return searchPermissionEnqueueService().permissionsChangedEvent(id, true);
  }

  /**
   * Writes a folder's search document out at once, so the folder can be found when the request is
   * answered. The change is already committed with its {@link #folderChangedEvent}, which does the same
   * work, so a failure here does not fail the request.
   */
  protected void indexFolderNow(FolderServerFolder folder, CedarRequestContext c) {
    try {
      nodeIndexingService().indexDocument(folder, c);
    } catch (Exception e) {
      log.warn("The search document of folder {} waits for the worker: {}", folder.getId(), e.toString());
    }
  }

  /** The same for a folder that was deleted. */
  protected void removeFolderFromIndexNow(CedarFilesystemResourceId id) {
    try {
      removeIndexDocument(id);
    } catch (Exception e) {
      log.warn("The search document of deleted folder {} waits for the worker: {}", id.getId(), e.toString());
    }
  }

  protected void updateIndexResource(FolderServerArtifact artifact, CedarRequestContext c) throws CedarProcessingException {
    if (versionProjectionService == null) throw new CedarProcessingException("Artifact projection service unavailable");
    versionProjectionService.refresh(artifact.getId(), nodeIndexingService(), c);
  }

  protected void updateIndexResource(FolderServerArtifact artifact, CedarRequestContext c, boolean retryRemove) throws CedarProcessingException {
    updateIndexResource(artifact, c);
  }

  protected static final String IS_OPEN = "isOpen";

  /**
   * Applies {@code PATCH {"isOpen": …}} to the artifact at {@code id}, which must be of {@code resourceType}.
   * The caller needs the manageOpenView capability and the artifact's ETag in If-Match.
   */
  protected Response patchArtifactOpenState(CedarResourceType resourceType, String id, CedarRequestContext c) throws CedarException {
    c.must(c.user()).be(org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn);
    CedarUntypedArtifactId artifactId = CedarUntypedArtifactId.build(linkedDataUtil.resolveResourceId(resourceType, id));
    boolean open = requestedOpenState(c);
    userMustHaveCapabilityOnArtifact(c, artifactId, ResourceCapability.MANAGE_OPENVIEW);

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    FolderServerArtifact current = folderSession.findArtifactById(artifactId);
    if (current == null || current.getType() != resourceType) {
      return CedarResponse.notFound().id(artifactId).errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
          .message("No " + resourceType.getValue() + " has this identifier").build();
    }
    RevisionPrecondition precondition = openStatePrecondition(c);
    if (precondition == null) {
      return openStatePreconditionRequired(artifactId.getId());
    }
    try {
      VersionedResource<FolderServerArtifact> updated = open
          ? folderSession.setOpen(artifactId, precondition)
          : folderSession.setNotOpen(artifactId, precondition);
      if (updated == null) {
        return CedarResponse.notFound().id(artifactId).errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
            .message("The artifact can not be found by id").build();
      }
      // The indexed document carries isOpen, and search listings derive the OpenView actions from it.
      // The graph change recorded its own projection job, so this writes that job out. Recording a
      // second one cost every toggle another turn at the lifecycle lock.
      completeVersionProjections(c, List.of(artifactId.getId()));
      return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(updated.revision()))
          .entity(updated.resource()).build();
    } catch (RevisionConflictException e) {
      return openStatePreconditionFailed(e);
    }
  }

  /**
   * Applies {@code PATCH {"isOpen": …}} to the folder at {@code id}. The caller needs the manageOpenView
   * capability and the folder's ETag in If-Match.
   */
  protected Response patchFolderOpenState(String id, CedarRequestContext c) throws CedarException {
    c.must(c.user()).be(org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn);
    CedarFolderId folderId = CedarFolderId.build(linkedDataUtil.resolveResourceId(CedarResourceType.FOLDER, id));
    boolean open = requestedOpenState(c);
    userMustHaveCapabilityOnFolder(c, folderId, ResourceCapability.MANAGE_OPENVIEW);

    RevisionPrecondition precondition = openStatePrecondition(c);
    if (precondition == null) {
      return openStatePreconditionRequired(folderId.getId());
    }
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    try {
      VersionedResource<FolderServerFolder> updated = open
          ? folderSession.setOpen(folderId, precondition, folderOpenStateChangedEvent(folderId))
          : folderSession.setNotOpen(folderId, precondition, folderOpenStateChangedEvent(folderId));
      if (updated == null) {
        return CedarResponse.notFound().id(folderId).errorKey(CedarErrorKey.FOLDER_NOT_FOUND)
            .message("The folder can not be found by id").build();
      }
      indexFolderNow(updated.resource(), c);
      return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(updated.revision()))
          .entity(updated.resource()).build();
    } catch (RevisionConflictException e) {
      return openStatePreconditionFailed(e);
    }
  }

  // The body is closed: isOpen is required, must be a JSON boolean, and nothing else may accompany it.
  private boolean requestedOpenState(CedarRequestContext c) throws CedarException {
    JsonNode body = c.request().getRequestBody().mustHaveOnly(IS_OPEN).asJson();
    JsonNode isOpen = body == null || !body.isObject() ? null : body.get(IS_OPEN);
    if (isOpen == null || !isOpen.isBoolean()) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .errorKey(isOpen == null ? CedarErrorKey.MISSING_DATA : CedarErrorKey.INVALID_DATA)
          .message("The body must be {\"isOpen\": true} or {\"isOpen\": false}")
          .parameter(IS_OPEN, isOpen == null ? null : isOpen.toString()));
    }
    return isOpen.booleanValue();
  }

  private @Nullable RevisionPrecondition openStatePrecondition(CedarRequestContext c) {
    String ifMatch = c.getIfMatchHeader();
    return ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch) ? null
        : RevisionPreconditionParser.parse(ifMatch);
  }

  private Response openStatePreconditionRequired(String id) {
    return CedarResponse.preconditionRequired()
        .id(id)
        .message("Changing OpenView visibility requires the resource's ETag in If-Match")
        .build();
  }

  private Response openStatePreconditionFailed(RevisionConflictException e) {
    return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
        .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
        .message("The resource's OpenView state has changed since it was read")
        .build();
  }

  protected void removeIndexDocument(CedarFilesystemResourceId resourceId) throws CedarProcessingException {
    nodeIndexingService().removeDocumentFromIndex(resourceId);
  }

  protected Response updateFolderNameAndDescriptionInGraphDb(CedarRequestContext c, CedarFolderId folderId) throws CedarException {
    return updateFolderNameAndDescriptionInGraphDb(c, folderId,
        c.request().getRequestBody().get(SCHEMA_ORG_NAME),
        c.request().getRequestBody().get(SCHEMA_ORG_DESCRIPTION), false);
  }

  protected Response updateFolderNameAndDescriptionInGraphDb(CedarRequestContext c, CedarFolderId folderId,
      CedarParameter name, CedarParameter description, boolean replace) throws CedarException {
    String ifMatch = c.getIfMatchHeader();
    if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
      return CedarResponse.preconditionRequired()
          .message("Updating a folder requires the ETag returned by GET in If-Match")
          .build();
    }
    RevisionPrecondition precondition = RevisionPreconditionParser.parse(ifMatch);
    userMustHaveCapabilityOnFolder(c, folderId, ResourceCapability.UPDATE_RESOURCE);

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    FolderServerFolder folderServerFolder = folderSession.findFolderById(folderId);

    String oldName = folderServerFolder.getName();

    name.trim();

    String nameV = null;
    if (!name.isEmpty()) {
      nameV = presentValue(name);
      NameLength.check(nameV);
      String refusedCharacter = folderSession.refusedFolderNameCharacter(nameV);
      if (refusedCharacter != null) {
        return invalidFolderNameResponse(CedarErrorKey.UPDATE_INVALID_FOLDER_NAME, nameV, refusedCharacter);
      }
      // A user's home folder and the system folders carry meaningful, fixed names, and delete already
      // refuses to remove them. Renaming one was still possible, which left the instance in a state
      // its own conventions do not expect. Only the name is guarded; a description change is harmless.
      if (!nameV.equals(oldName) && (folderServerFolder.isUserHome() || folderServerFolder.isSystem())) {
        return CedarResponse.badRequest()
            .id(folderId)
            .errorKey(CedarErrorKey.FOLDER_CAN_NOT_BE_CHANGED)
            .errorReasonKey(folderServerFolder.isUserHome()
                ? CedarErrorReasonKey.USER_HOME_FOLDER : CedarErrorReasonKey.SYSTEM_FOLDER)
            .message("Home and system folders can not be renamed")
            .parameter("name", nameV)
            .build();
      }
      // The graph's constraint covers folders alone, so the lookup that refuses a new folder under a name
      // that any other item has refuses a rename too. A change of case or no change keeps the folder's own name.
      if (!nameV.toLowerCase(Locale.ROOT).equals(oldName.toLowerCase(Locale.ROOT)) && nameIsTaken(folderSession, folderServerFolder, nameV)) {
        return siblingNameConflictResponse(nameV);
      }
    }

    description.trim();

    boolean descriptionPresent = replace || !description.isMissing();
    String descriptionV = description.stringValue();

    if (name.isEmpty() && !descriptionPresent) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.MISSING_NAME_AND_DESCRIPTION)
          .message("You must supply the new description or the new name of the folder!")
          .parameter(SCHEMA_ORG_NAME, nameV)
          .parameter(SCHEMA_ORG_DESCRIPTION, descriptionV)
          .operation(CedarOperations.update(FolderServerFolder.class, "id", folderId.getId()))
          .build();
    }

    FolderServerFolder folder = folderSession.findFolderById(folderId);
    if (folder == null) {
      return CedarResponse.notFound()
          .id(folderId)
          .errorKey(CedarErrorKey.FOLDER_NOT_FOUND)
          .message("The folder can not be found by id")
          .operation(CedarOperations.update(FolderServerFolder.class, "id", folderId.getId()))
          .build();
    } else {
      Map<NodeProperty, String> updateFields = new HashMap<>();
      if (descriptionPresent) {
        updateFields.put(NodeProperty.DESCRIPTION, descriptionV);
      }
      if (nameV != null) {
        updateFields.put(NodeProperty.NAME, nameV);
        updateFields.put(NodeProperty.NAME_LOWER, nameV.toLowerCase(Locale.ROOT));
      }
      VersionedResource<FolderServerFolder> updatedSnapshot;
      try {
        updatedSnapshot = folderSession.updateFolderById(folderId, updateFields, precondition, folderChangedEvent(folderId));
      } catch (SiblingNameConflictException e) {
        return siblingNameConflictResponse(nameV);
      } catch (RevisionConflictException e) {
        return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
            .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
            .message("The folder has been updated since it was read")
            .build();
      }
      if (updatedSnapshot == null) {
        return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
            .message("The folder was deleted before the update could be applied")
            .build();
      }
      FolderServerFolder folderServerFolderUpdated = updatedSnapshot.resource();

      indexFolderNow(folderServerFolderUpdated, c);

      ProvenanceNameUtil.addProvenanceDisplayName(folderServerFolderUpdated);
      return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(updatedSnapshot.revision()))
          .entity(folderServerFolderUpdated).build();
    }
  }

  /**
   * The artifact's version history, newest first, holding only the versions the caller can read. A version
   * the caller cannot read is left out of the count as well as the list, so the answer does not disclose it.
   */
  protected Response generateNodeVersionsResponse(CedarRequestContext c, CedarSchemaArtifactId artifactId) throws CedarException {
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);

    FolderServerArtifact artifact = folderSession.findArtifactById(artifactId);
    if (artifact == null) {
      return CedarResponse.notFound()
          .errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
          .message("Artifact not found")
          .parameter("id", artifactId)
          .build();
    }

    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);

    userMustHaveCapability(permissionSession, artifactId, ResourceCapability.READ_RESOURCE);

    if (!artifact.getType().isVersioned()) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("Invalid artifact type")
          .parameter("artifactType", artifact.getType().getValue())
          .build();
    }

    List<FolderServerArtifactExtract> resources = folderSession.getVersionHistoryWithPermission(artifactId);
    for (FolderServerResourceExtract node : resources) {
      ProvenanceNameUtil.addProvenanceDisplayName(node);
    }

    Map<String, Object> body = new java.util.LinkedHashMap<>();
    body.put("resources", resources);
    body.put("totalCount", (long) resources.size());
    body.put("nodeListQueryType", NodeListQueryType.ALL_VERSIONS);
    body.put("request", Map.of("id", artifactId.getId()));
    body.put("@context", org.metadatacenter.util.FolderServerNodeContext.getContext());

    return Response.ok().entity(body).build();
  }

  protected void userMustHaveCapability(ResourcePermissionServiceSession permissionServiceSession,
                                        CedarFilesystemResourceId resourceId,
                                        ResourceCapability capability) throws CedarException {
    if (!permissionServiceSession.userHasCapability(resourceId, capability)) {
      throw new CedarPermissionException("You do not have the required capability on the resource")
          .errorKey(capability == ResourceCapability.READ_RESOURCE
              ? CedarErrorKey.NO_READ_ACCESS_TO_RESOURCE : CedarErrorKey.NO_WRITE_ACCESS_TO_RESOURCE)
          .parameter("requiredCapability", capability)
          .parameter("resourceId", resourceId.getId());
    }
  }


  protected Response generateArtifactReportResponse(CedarRequestContext c, CedarArtifactId artifactId) throws CedarException {
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);

    try {
      return readArtifactReport(c, artifactId, folderSession);
    } catch (CedarPermissionException denied) {
      // A deletion between the existence and permission reads also removes the grant.
      if (folderSession.findArtifactById(artifactId) == null) return missingReportArtifact(artifactId);
      throw denied;
    } catch (RuntimeException failure) {
      // A missing ancestor alone does not prove that the requested artifact is gone.
      if (couldBeConcurrentDeletion(failure) && folderSession.findArtifactById(artifactId) == null) {
        return missingReportArtifact(artifactId);
      }
      throw failure;
    }
  }

  private static boolean couldBeConcurrentDeletion(RuntimeException failure) {
    // Neo4j can lose a path node while streaming the result. The graph adapter wraps driver errors.
    Throwable cause = failure instanceof ClientException ? failure : failure.getCause();
    if (cause instanceof ClientException graph) {
      return "Neo.ClientError.Statement.EntityNotFound".equals(graph.code());
    }
    // A node re-read for the report's categories can also lose its properties before decoding.
    // A present but unknown type is a compatibility error, never evidence of deletion.
    if (failure instanceof IllegalStateException && cause instanceof InvalidTypeIdException missing
        && missing.getTypeId() == null && missing.getBaseType() != null) {
      var type = missing.getBaseType().getRawClass();
      return FileSystemResource.class.isAssignableFrom(type) || FolderServerResourceExtract.class.isAssignableFrom(type);
    }
    return false;
  }

  private static Response missingReportArtifact(CedarArtifactId artifactId) {
    return CedarResponse.notFound()
        .errorKey(CedarErrorKey.ARTIFACT_NOT_FOUND)
        .message("Resource not found")
        .parameter("id", artifactId)
        .build();
  }

  private Response readArtifactReport(CedarRequestContext c, CedarArtifactId artifactId,
                                      FolderServiceSession folderSession) throws CedarException {
    FolderServerArtifact artifact = folderSession.findArtifactById(artifactId);
    if (artifact == null) return missingReportArtifact(artifactId);

    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);

    userMustHaveCapability(permissionSession, artifactId, ResourceCapability.READ_RESOURCE);

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);
    var access = GraphDbPermissionReader.preparePath(c, folderSession, permissionSession, artifact);

    if (access == null && folderSession.findArtifactById(artifactId) == null) return missingReportArtifact(artifactId);

    FolderServerArtifactReport resourceReport = ArtifactReportUtil.getArtifactReport(c, artifact, folderSession, permissionSession,
        categorySession, access);

    ProvenanceNameUtil.addProvenanceDisplayName(resourceReport);
    ProvenanceNameUtil.addProvenanceDisplayNames(resourceReport);
    TrustedByUtil.decorateWithTrustedBy(resourceReport, cedarConfig.getTrustedFolders().getFoldersMap());

    return Response.ok(resourceReport).build();
  }

  protected FolderServerCategoryCurrentUserReport userMustHaveCategoryCapability(
      CedarRequestContext context, CedarCategoryId categoryId, CategoryCapability capability) throws CedarException {
    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(context);
    CategoryPermissionServiceSession categoryPermissionSession =
        dataServices.getCategoryPermissionServiceSession(context);

    FolderServerCategoryCurrentUserReport fsCategory = GraphDbPermissionReader.getCategoryCurrentUserReport(categorySession,
        categoryPermissionSession, categoryId);
    if (fsCategory == null) {
      throw new CedarObjectNotFoundException("Category not found by id")
          .errorKey(CedarErrorKey.CATEGORY_NOT_FOUND)
          .parameter("categoryId", categoryId);
    }
    if (fsCategory.getCurrentUserPermissions().getCapabilities().contains(capability)) {
      return fsCategory;
    }
    // The report is assembled from more than one read of the graph, and a category deleted between
    // them reports no capabilities at all. That is absence rather than refusal, so a racing delete
    // answers 404 like any other request for a category that is gone.
    if (categorySession.getCategoryById(categoryId) == null) {
      throw new CedarObjectNotFoundException("Category not found by id")
          .errorKey(CedarErrorKey.CATEGORY_NOT_FOUND)
          .parameter("categoryId", categoryId);
    }
    throw new CedarPermissionException("You do not have the required capability on the category")
        .errorKey(capability == CategoryCapability.READ_CATEGORY
            ? CedarErrorKey.NO_READ_ACCESS_TO_CATEGORY : CedarErrorKey.NO_WRITE_ACCESS_TO_CATEGORY)
        .parameter("requiredCapability", capability)
        .parameter("categoryId", categoryId);
  }

  protected FolderServerArtifactCurrentUserReport getArtifactReport(CedarRequestContext context, CedarArtifactId artifactId) throws CedarException {
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(context);
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(context);
    FolderServerArtifactCurrentUserReport report =
        GraphDbPermissionReader.getArtifactCurrentUserReport(context, folderSession, permissionSession, artifactId);
    // The reader answers null only when it is given no identifier.
    if (report == null) {
      throw new IllegalStateException("No report was built for the artifact " + artifactId.getId());
    }
    return report;
  }

  protected Response renameResource(CedarResourceType expectedType, String id, CedarRequestContext c) throws CedarException {
    c.must(c.user()).be(LoggedIn);

    id = linkedDataUtil.resolveResourceId(expectedType, id);
    c.request().getRequestBody().mustHaveOnly(SCHEMA_ORG_NAME, SCHEMA_ORG_DESCRIPTION);
    JsonNode patch = c.request().getRequestBody().asJson();
    if (patch == null || !patch.isObject() || patch.isEmpty()
        || patch.has(SCHEMA_ORG_NAME) && !patch.get(SCHEMA_ORG_NAME).isTextual()
        || patch.has(SCHEMA_ORG_DESCRIPTION) && !patch.get(SCHEMA_ORG_DESCRIPTION).isTextual()
            && !patch.get(SCHEMA_ORG_DESCRIPTION).isNull()) {
      return CedarResponse.badRequest().message("Provide schema:name as a string and/or schema:description as a string or null").build();
    }
    CedarParameter nameParam = c.request().getRequestBody().get(SCHEMA_ORG_NAME);
    CedarParameter descriptionParam = c.request().getRequestBody().get(SCHEMA_ORG_DESCRIPTION);
    c.must(c.request().getRequestBody()).be(NonEmpty);
    id = linkedDataUtil.resolveResourceId(expectedType, id);

    CedarResourceId untypedResourceId = CedarUntypedResourceId.build(id);
    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);

    CedarResourceType resourceType = folderSession.getResourceType(untypedResourceId);
    if (resourceType == null || resourceType != expectedType) {
      throw new CedarObjectNotFoundException("Resource not found by id")
          .errorKey(CedarErrorKey.NODE_NOT_FOUND)
          .parameter("resourceId", untypedResourceId);
    }
    CedarFilesystemResourceId fsResourceId = filesystemResourceId(id, resourceType);

    userMustHaveCapabilityOnFilesystemResource(c, fsResourceId,
        org.metadatacenter.server.security.model.permission.resource.ResourceCapability.UPDATE_RESOURCE);

    String name = null;
    if (!nameParam.isEmpty()) {
      name = nameParam.stringValue();
    }
    boolean descriptionPresent = !descriptionParam.isMissing();
    String description = descriptionParam.stringValue();

    boolean isFolder = false;

    CedarPermission permission = null;
    switch (resourceType) {
      case FIELD:
        permission = CedarPermission.TEMPLATE_FIELD_UPDATE;
        break;
      case ELEMENT:
        permission = CedarPermission.TEMPLATE_ELEMENT_UPDATE;
        break;
      case TEMPLATE:
        permission = CedarPermission.TEMPLATE_UPDATE;
        break;
      case INSTANCE:
        permission = CedarPermission.TEMPLATE_INSTANCE_UPDATE;
        break;
      case VALUE_CONSTRAINT:
        // Only the value-constraint resource asks for this type, after its definition-writes check.
        permission = CedarPermission.VALUE_CONSTRAINT_UPDATE;
        break;
      case FOLDER:
        permission = CedarPermission.FOLDER_UPDATE;
        isFolder = true;
        break;
      default:
        break;
    }

    if (permission == null) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.UNKNOWN_RESOURCE_TYPE)
          .message("Unknown resource type:" + resourceType.getValue())
          .parameter("resourceType", resourceType.getValue())
          .build();
    }

    // Check update permission
    c.must(c.user()).have(permission);

    String expectedEtag = c.getIfMatchHeader();
    if (expectedEtag == null || RevisionPreconditionParser.isAbsent(expectedEtag)) {
      return CedarResponse.preconditionRequired()
          .message("Renaming a resource requires the ETag returned by GET in If-Match")
          .build();
    }

    if (isFolder) {
      return updateFolderNameAndDescriptionInGraphDb(c, (CedarFolderId) fsResourceId);
    } else {
      String artifactServerUrl = microserviceUrlUtil.getArtifact().getArtifactTypeWithId(resourceType, (CedarArtifactId) fsResourceId);

      ClassicHttpResponse templateCurrentProxyResponse = new ArtifactServiceClient(cedarConfig).get(artifactServerUrl, c);
      int currentStatusCode = templateCurrentProxyResponse.getCode();
      if (currentStatusCode != HttpStatus.SC_OK) {
        // artifact could not be retrieved
        return generateStatusResponse(templateCurrentProxyResponse);
      } else {
        HttpEntity currentTemplateEntity = templateCurrentProxyResponse.getEntity();
        String currentTemplateEntityContent;
        try {
          currentTemplateEntityContent = currentTemplateEntity == null ? null
              : EntityUtils.toString(currentTemplateEntity, StandardCharsets.UTF_8);
        } catch (IOException | ParseException e) {
          throw new CedarProcessingException(e);
        }
        if (currentTemplateEntityContent != null && !currentTemplateEntityContent.isBlank()) {
          try {
            JsonNode currentTemplateJsonNode = JsonMapper.STRICT_MAPPER.readTree(currentTemplateEntityContent);
            String currentName = ModelUtil.extractNameFromResource(resourceType, currentTemplateJsonNode).getValue();
            String currentDescription = ModelUtil.extractDescriptionFromResource(resourceType, currentTemplateJsonNode).getValue();
            String publicationStatusString = ModelUtil.extractPublicationStatusFromResource(resourceType, currentTemplateJsonNode).getValue();
            BiboStatus biboStatus = BiboStatus.forValue(publicationStatusString);
            if (biboStatus == BiboStatus.PUBLISHED) {
              return CedarResponse.badRequest()
                  .errorKey(CedarErrorKey.PUBLISHED_ARTIFACT_CAN_NOT_BE_CHANGED)
                  .message("The artifact can not be changed since it is published!")
                  .parameter("name", currentName)
                  .build();
            }
            boolean changeName = false;
            boolean changeDescription = false;
            if (name != null && !name.equals(currentName)) {
              changeName = true;
            }
            if (descriptionPresent && !java.util.Objects.equals(description, currentDescription)) {
              changeDescription = true;
            }
            if (changeName || changeDescription) {
              if (changeName) {
                updateNameInObject(currentTemplateJsonNode, name);
              }
              if (changeDescription) {
                updateDescriptionInObject(currentTemplateJsonNode, description);
              }
              return executeResourceCreateOrUpdateViaPut(c, resourceType, (CedarArtifactId) fsResourceId,
                  Optional.empty(), JsonMapper.STRICT_MAPPER.writeValueAsString(currentTemplateJsonNode), false,
                  expectedEtag);
            } else {
              return CedarResponse.badRequest()
                  .errorKey(CedarErrorKey.NOTHING_TO_DO)
                  .message("The name and the description are unchanged. There is nothing to do!")
                  .parameter(SCHEMA_ORG_NAME, name)
                  .parameter(SCHEMA_ORG_DESCRIPTION, description)
                  .build();
            }
          } catch (IOException e) {
            throw new CedarProcessingException(e);
          }
        }
        return CedarResponse.badGateway()
            .message("Artifact service returned an empty artifact")
            .id(fsResourceId)
            .build();
      }
    }
  }


  protected Response transferResourceOwnership(CedarResourceType expectedType, String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(expectedType, id);
    c.request().getRequestBody().mustHaveOnly("newOwnerId");
    CedarParameter newOwnerIdParam = c.request().getRequestBody().get("newOwnerId");
    c.must(newOwnerIdParam).be(NonEmpty);

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    CedarResourceId untypedId = CedarUntypedResourceId.build(linkedDataUtil.resolveResourceId(expectedType, id));
    CedarResourceType resourceType = folderSession.getResourceType(untypedId);
    boolean permissionControlledResource = resourceType == expectedType && switch (resourceType) {
      case FOLDER, FIELD, ELEMENT, TEMPLATE, INSTANCE, VALUE_CONSTRAINT -> true;
      default -> false;
    };
    if (!permissionControlledResource) {
      throw new CedarObjectNotFoundException("Resource not found by id")
          .errorKey(CedarErrorKey.NODE_NOT_FOUND)
          .parameter("resourceId", untypedId);
    }
    CedarFilesystemResourceId resourceId = filesystemResourceId(untypedId.getId(), resourceType);
    userMustHaveCapabilityOnFilesystemResource(c, resourceId, ResourceCapability.TRANSFER_OWNERSHIP);

    String ifMatch = c.getIfMatchHeader();
    if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
      return CedarResponse.preconditionRequired()
          .id(resourceId)
          .message("Transferring ownership requires the permissions ETag in If-Match")
          .build();
    }

    ResourcePermissionServiceSession permissions = dataServices.getResourcePermissionServiceSession(c);
    BackendCallResult<VersionedResourcePermissions> result;
    try {
      // The search event commits in the transfer's own transaction, as a permissions change's does.
      result = permissions.transferResourceOwnership(resourceId,
          CedarUserId.build(presentValue(newOwnerIdParam)), RevisionPreconditionParser.parse(ifMatch),
          searchPermissionEnqueueService().permissionsChangedEvent(resourceId, resourceType == CedarResourceType.FOLDER));
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .id(resourceId)
          .message("The resource permissions have changed since they were read")
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .build();
    }
    if (result.isError()) {
      throw new CedarBackendException(result);
    }

    VersionedResourcePermissions transferred = payloadOf(result);
    return Response.ok(transferred.content())
        .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(transferred.revision()))
        .build();
  }

  /**
   * Whether an incoming If-Match header satisfies the artifact's current ETag, handling {@code *},
   * opaque quoted tags, and numeric revision lists.
   */
  protected static boolean etagMatches(@Nullable String ifMatch, String currentEtag) {
    if (ifMatch == null || currentEtag == null) {
      return false;
    }
    String trimmed = ifMatch.trim();
    if ("*".equals(trimmed) || trimmed.equals(currentEtag.trim())) {
      return true;
    }
    var expected = RevisionPreconditionParser.parse(trimmed);
    var current = RevisionPreconditionParser.parse(currentEtag);
    return !current.revisions().isEmpty() && current.revisions().stream().anyMatch(expected::matches);
  }

}
