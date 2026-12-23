package org.metadatacenter.cedar.resource.resources;

import org.metadatacenter.error.CedarErrorKey;
import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.artifact.ArtifactDocument;
import org.metadatacenter.cedar.resource.model.KeycloakLoginEvent;
import org.metadatacenter.cedar.resource.security.AdminCommand;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.request.OutputFormatType;
import org.metadatacenter.model.request.OutputFormatTypeDetector;
import org.metadatacenter.model.rdf.RdfConversionException;
import org.metadatacenter.model.trimmer.JsonLdDocument;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.UserServiceSession;
import org.metadatacenter.server.security.model.user.CedarSuperRole;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserExtract;
import org.metadatacenter.server.security.util.CedarUserUtil;
import org.metadatacenter.server.service.UserService;
import org.metadatacenter.util.http.ProxyUtil;
import org.metadatacenter.util.CedarUserNameUtil;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.core.HttpHeaders;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.util.Optional;

import static org.metadatacenter.constant.CedarQueryParameters.QP_COMPACT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_FORMAT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_RESOURCE_TYPE;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import org.jspecify.annotations.Nullable;

@Path("/")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Command")
@SecurityRequirement(name = "api_key")
public class CommandGenericResource extends AbstractResourceServerResource {

  private static final Logger log = LoggerFactory.getLogger(CommandGenericResource.class);
  private static @Nullable UserService userService;

  private static UserService userService() {
    UserService service = userService;
    if (service == null)
      throw new IllegalStateException("The resource server's user service was not injected");
    return service;
  }

  public CommandGenericResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  public static void injectUserService(UserService us) {
    userService = us;
  }

  private static Response doConvert(JsonNode resourceNode, OutputFormatType formatType) throws CedarException {
    // A switch expression over the enum, with no default: a format this cannot render is a compile
    // error, not a runtime 500 with no decided status.
    return switch (formatType) {
      case JSONLD -> Response.ok(resourceNode, MediaType.APPLICATION_JSON).build();
      case JSON -> Response.ok(getJsonString(resourceNode), MediaType.APPLICATION_JSON).build();
      case RDF_NQUAD -> Response.ok(getRdfString(resourceNode), "application/n-quads").build();
    };
  }

  private static JsonNode getJsonString(JsonNode resourceNode) {
    return new JsonLdDocument(resourceNode).asJson();
  }

  private static String getRdfString(JsonNode resourceNode) throws CedarException {
    try {
      return new JsonLdDocument(resourceNode).asRdf();
    } catch (RdfConversionException e) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("The request body could not be converted to RDF: " + e.getMessage()));
    }
  }

  // This is the endpoint called by the Keycloak Event Listener
  @Consumes(MediaType.APPLICATION_JSON)
  public Response authUserCallback() throws CedarException {
    CedarRequestContext adminContext = buildRequestContext();
    AdminCommand.AUTH_USER_CALLBACK.enforce(adminContext);

    JsonNode jsonBody = adminContext.request().getRequestBody().mustHaveOnly("event", "eventUser").asJson();
    if (jsonBody == null || !jsonBody.isObject()) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("The request body must be a JSON object")
          .build();
    }

    JsonNode eventNode = jsonBody.get("event");
    JsonNode eventUserNode = jsonBody.get("eventUser");
    if (eventNode == null || !eventNode.isObject() || eventUserNode == null || !eventUserNode.isObject()) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("Both 'event' and 'eventUser' must be JSON objects")
          .build();
    }
    if (eventNode.hasNonNull("clientId") && !eventNode.get("clientId").isTextual()) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("'event.clientId' must be a string")
          .build();
    }

    KeycloakLoginEvent event;
    CedarUserExtract targetUser;
    try {
      event = KeycloakLoginEvent.read(eventNode);
      targetUser = JsonMapper.STRICT_MAPPER.treeToValue(eventUserNode, CedarUserExtract.class);
    } catch (JsonProcessingException e) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("Invalid 'event' or 'eventUser' payload: " + e.getOriginalMessage())
          .build();
    }

    if (event == null || targetUser == null) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("Both 'event' and 'eventUser' must be provided")
          .build();
    }

    if (event.hasClient()) {
      if (targetUser.getId() == null || targetUser.getId().isBlank() || targetUser.getResourceId() == null) {
        return CedarResponse.badRequest()
            .errorKey(CedarErrorKey.INVALID_DATA)
            .message("'eventUser.@id' must be provided")
            .build();
      }
      try {
        CedarUser user = createUserRelatedObjects(userService(), targetUser);
        CedarRequestContext userContext = CedarRequestContextFactory.fromUser(user);

        UserServiceSession userSession = dataServices.getUserServiceSession(userContext);
        userSession.addUserToEverybodyGroup(user.getResourceId());

        FolderServiceSession folderSession = dataServices.getFolderServiceSession(userContext);
        folderSession.ensureUserHomeExists();

        updateHomeFolderId(userContext, userService(), user);
      } catch (CedarException e) {
        throw e;
      } catch (Exception e) {
        throw new CedarProcessingException(e);
      }
    }

    return Response.noContent().build();
  }

  private CedarUser createUserRelatedObjects(UserService userService, CedarUserExtract eventUser) throws CedarException {
    CedarUser existingUser = null;
    try {
      existingUser = userService.findUser(eventUser.getResourceId());
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }

    if (existingUser != null) {
      return existingUser;
    }

    CedarUser user = CedarUserUtil.createUserFromBlueprint(cedarConfig.getBlueprintUserProfile(), eventUser, CedarSuperRole.NORMAL, cedarConfig,
        null);
    if (CedarUserNameUtil.getDisplayName(cedarConfig, user) == null) {
      throw new CedarBadRequestException(new CedarErrorPack()
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("Cannot provision user " + user.getId() + ": at least one of firstName, lastName, or email is required"));
    }
    CedarUser created = userService.createUser(user);
    if (created == null) {
      throw new CedarProcessingException("The user " + user.getId() + " could not be created");
    }
    return created;
  }

  private void updateHomeFolderId(CedarRequestContext cedarRequestContext, UserService userService, CedarUser user) {
    FolderServiceSession neoSession = dataServices.getFolderServiceSession(cedarRequestContext);

    FolderServerFolder userHomeFolder = neoSession.findHomeFolderOf();

    if (userHomeFolder != null) {
      try {
        userService.setHomeFolderId(user.getResourceId(), userHomeFolder.getId());
      } catch (Exception e) {
        log.error("Error while updating user: " + user.getEmail(), e);
      }
    }
  }

  @POST
  @Timed
  @Path("/artifact-conversions")
  @Operation(summary = "Convert a resource", description = "Convert the resource supplied in the request body to the "
      + "requested output format. Nothing is stored. "
      + "A standalone value constraint can be sent as JSON, or as YAML in the full or minimal form; the compact form "
      + "is refused. It is read with the same rules as a create and can be converted to JSON-LD, JSON, or full or "
      + "compact YAML, chosen by format and compact, or by the Accept header when format is absent. It has no RDF "
      + "form. Conversion of a supplied definition requires authentication. "
      + "A field, element or template that holds a value-constraint binding is converted only when every binding "
      + "identifies a published revision the caller can read, at exactly the stated version, and its effective "
      + "rules match that revision. A missing and an unreadable revision are refused alike. A verified JSON "
      + "schema with bindings also supports full or compact YAML output. Any other artifact is "
      + "converted as before and must be JSON.")
  @RequestBody(description = "The artifact to convert. YAML is accepted only for a value constraint.", required = true,
      content = {
          @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ArtifactDocument.class)),
          @Content(mediaType = HttpConstants.CONTENT_TYPE_APPLICATION_YAML, schema = @Schema(type = "string",
              description = "A value constraint in the full or minimal YAML form.")),
          @Content(mediaType = "application/yaml", schema = @Schema(type = "string",
              description = "A value constraint in the full or minimal YAML form."))
      })
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The converted artifact, in the requested format",
          content = {
              @Content(mediaType = MediaType.APPLICATION_JSON, schema = @Schema(implementation = ArtifactDocument.class)),
              @Content(mediaType = "application/n-quads", schema = @Schema(type = "string",
                  description = "The artifact as RDF N-Quads, one statement per line.")),
              @Content(mediaType = HttpConstants.CONTENT_TYPE_APPLICATION_YAML, schema = @Schema(type = "string",
                  description = "A value constraint in the full or compact YAML form.")),
              @Content(mediaType = "application/yaml", schema = @Schema(type = "string",
                  description = "A value constraint in the full or compact YAML form."))
          }),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Bad request, an invalid value constraint or binding, or compact requested without YAML. "
              + "A value-constraint refusal names its errorReasonKey and, where known, the path of the offending key"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Forbidden, a referenced value constraint is missing or not readable, or binding resolution "
              + "is disabled on this deployment"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "406", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "The requested representation is not available, such as RDF for a value constraint"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Unsupported media type, or a YAML body that is not a value constraint"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "A referenced value constraint could not be verified; the request can be retried")
  })
  @Consumes({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @Produces({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  public Response convertResource(
      @Parameter(description = "Output format. The allowed values are: 'jsonld', 'json', 'rdf-nquad', and 'yaml' for a "
          + "value constraint or a bound schema. A value constraint has no 'rdf-nquad' form.",
          schema = @Schema(type = "string", allowableValues = {"jsonld", "json", "rdf-nquad", "yaml"}))
      @QueryParam(QP_FORMAT) Optional<String> format,
      @Parameter(description = "Produce compact YAML for a value constraint or bound schema. Requires YAML output.")
      @QueryParam(QP_COMPACT) Optional<Boolean> compactParam,
      @Parameter(hidden = true) String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    // The body is taken as a parameter, so it is read here rather than from the request context, whose entity
    // stream is spent by then.
    try {
      if (ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType())) {
        if (!ValueConstraintCommandBody.isValueConstraintYaml(requestBody)) {
          throw ValueConstraintCommandBody.unsupportedYamlConversion();
        }
        JsonNode converted = ValueConstraintCommandBody.json(ValueConstraintCommandBody.yamlAsJson(requestBody));
        if (!(converted instanceof ObjectNode definition)) {
          throw ValueConstraintCommandBody.refusal(org.metadatacenter.http.CedarResponseStatus.BAD_REQUEST, null, null,
              "The value constraint could not be read");
        }
        return convertValueConstraint(definition, format, compactParam);
      }

      JsonNode resourceNode = ValueConstraintCommandBody.json(requestBody);
      if (resourceNode == null || !resourceNode.isObject()) {
        throw ValueConstraintCommandBody.refusal(org.metadatacenter.http.CedarResponseStatus.BAD_REQUEST, null, null,
            "The request body must be a JSON object");
      }
      if (ValueConstraintCommandBody.isValueConstraint(resourceNode) && resourceNode instanceof ObjectNode definition) {
        return convertValueConstraint(definition, format, compactParam);
      }

      CedarResourceType boundKind = verifyBindingsForConversion(c, resourceNode);
      if (boundKind != null) {
        Optional<MediaType> negotiated = negotiatedArtifactResponseType();
        boolean yaml = format.filter(value -> !value.isEmpty()).map("yaml"::equals)
            .orElseGet(() -> negotiated.filter(ArtifactYamlTranscoder::isYaml).isPresent());
        if (yaml) {
          String mediaType = negotiated.filter(ArtifactYamlTranscoder::isYaml).map(MediaType::toString)
              .orElse(HttpConstants.CONTENT_TYPE_APPLICATION_YAML);
          try {
            return Response.ok(ArtifactYamlTranscoder.jsonToYaml(resourceNode, boundKind, compactParam.orElse(false)),
                mediaType).header(HttpHeaders.VARY, HttpHeaders.ACCEPT).build();
          } catch (RuntimeException invalid) {
            throw ValueConstraintCommandBody.unreadable(invalid, "The bound schema could not be rendered as YAML");
          }
        }
      }
      return doConvert(resourceNode, OutputFormatTypeDetector.detectFormat(format));
    } catch (SchemaBindingWrite.Refusal refusal) {
      return refusal.response;
    }
  }

  /** Reads a standalone value constraint as a create would and renders the requested representation. */
  private Response convertValueConstraint(ObjectNode submitted, Optional<String> format, Optional<Boolean> compact)
      throws CedarException {
    Optional<MediaType> negotiated = negotiatedArtifactResponseType();
    ValueConstraintCommandBody.Output output = ValueConstraintCommandBody.output(format, compact, negotiated);
    ObjectNode normalized = ValueConstraintCommandBody.normalized(submitted);
    return switch (output) {
      case JSONLD -> doConvert(normalized, OutputFormatType.JSONLD);
      case JSON -> doConvert(normalized, OutputFormatType.JSON);
      case YAML, COMPACT_YAML -> {
        String yamlType = negotiated.filter(ArtifactYamlTranscoder::isYaml).map(MediaType::toString)
            .orElse(HttpConstants.CONTENT_TYPE_APPLICATION_YAML);
        yield Response.ok(ValueConstraintCommandBody.yaml(normalized, output == ValueConstraintCommandBody.Output.COMPACT_YAML),
            yamlType).header(HttpHeaders.VARY, HttpHeaders.ACCEPT).build();
      }
    };
  }

  /**
   * Refuses to convert a schema whose bindings the caller cannot prove. Every binding must identify a published
   * revision the caller can read, at exactly the stated version, and the effective rules the body carries must
   * match it. A conversion has no resolver of its own, so a binding without its rules is refused rather than
   * rendered as an unconstrained field. A document that holds no binding is converted as before.
   */
  private @Nullable CedarResourceType verifyBindingsForConversion(CedarRequestContext c, JsonNode body) {
    if (!SchemaBindingWrite.bound(body)) {
      return null;
    }
    CedarResourceType kind = ValueConstraintCommandBody.schemaKind(body);
    if (kind == null) {
      // An instance can name a field anything, so only a document that is not an instance has to identify itself.
      if (body.has("schema:isBasedOn")) {
        return null;
      }
      throw ValueConstraintCommandBody.unidentifiedBoundSchema();
    }
    String json;
    try {
      json = JsonMapper.STRICT_MAPPER.writeValueAsString(body);
    } catch (JsonProcessingException e) {
      throw ValueConstraintCommandBody.unreadable(e, "The field binding or schema could not be read");
    }
    bindingWrite(c).prepare(kind, json, false, cedarConfig.getValueConstraintFeatures().isBindingWrites(), null);
    ValueConstraintCommandBody.requireResolved(kind, (ObjectNode) body);
    return kind;
  }

  @POST
  @Timed
  @Path("/artifact-validations/{resource_type}")
  @Operation(summary = "Validate resources", description = "Validate CEDAR resources (i.e., templates, elements, fields, "
          + "instances and value constraints) against the CEDAR meta-model. Nothing is stored. To "
          + "use this service you will need to append the resource text in the request body as the payload. "
          + "However, in the case of validating the template instance, you have an additional option to include "
          + "the template text by organizing them as follows: { \"schema\": <template text>, \"instance\": "
          + "<instance text> }. Raw JSON-LD instances preserve ordinary fields named instance or schema; "
          + "only the surrounding composite object treats these names as wrapper keys. "
          + "The validation service returns a JSON report with canSave, isValid, findings, warnings and errors. "
          + "A completed validation returns 200 "
          + "whether or not the artifact is valid; inspect the report to decide whether to save. "
          + "A value constraint can be sent as JSON, or as YAML in the full or minimal form. "
          + "The compact YAML form is refused. A value constraint is checked as its create would be, so a report "
          + "that it can be saved means a create would store it: while the deployment disables composition, a "
          + "definition stating an intersection, a reference or an exclusion is refused with 403 "
          + "(compositionDisabled), and every reference operand must identify a published coded revision the caller "
          + "can read, at exactly the stated version, without a cycle. A field, element or template that "
          + "holds a value-constraint binding is checked as a new use would be: every binding must identify a "
          + "published revision the caller can read, at exactly the stated version. A missing and an unreadable "
          + "revision are refused alike, before anything is validated.", tags = {"Validation", "Command"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The validation report",
          content = @Content(mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = CedarValidationReport.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Bad request, or a body or binding that can not be read. A value-constraint refusal names its "
              + "errorReasonKey and, where known, the path of the offending key"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Forbidden, a referenced value constraint is missing or not readable, binding resolution "
              + "is disabled on this deployment, or composition is disabled and a value constraint states a "
              + "composite rule (compositionDisabled)"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "A referenced value constraint could not be verified; the request can be retried")
  })
  @Consumes({MediaType.APPLICATION_JSON, HttpConstants.CONTENT_TYPE_APPLICATION_YAML, "application/yaml"})
  @RequestBody(description = "The artifact to validate, as JSON or YAML selected via the Content-Type header",
      required = true, content = @Content(schema = @Schema(ref = "#/components/schemas/ValidationTarget")))
  public Response validateResource(
      @Parameter(description = "The type of CEDAR resource. The allowed values are: 'field', 'element', 'template', "
          + "'instance', 'value-constraint'", required = true,
          schema = @Schema(type = "string", allowableValues = {"template", "element", "field", "instance",
              "value-constraint"}))
      @PathParam(QP_RESOURCE_TYPE) String resourceType,
      @Parameter(hidden = true) String requestBody) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    String url = microserviceUrlUtil.getArtifact().getValidateCommand(resourceType);

    // A YAML body is converted here rather than forwarded: the proxy sends JSON, and a client that
    // authors in YAML has to be able to ask whether its work is valid before sending it. Anything else
    // is forwarded as it always was, which keeps the JSON-only composite body — an instance together
    // with the template to validate it against — working unchanged.
    //
    // Outside the try, deliberately. A body that cannot be read is the client's mistake and answers
    // 400; inside, the catch below would turn that into a 500, which is the fault this route had in the
    // first place.
    //
    // The body is forwarded from the parameter rather than from the request context, for both
    // serializations: taking it as a parameter is what lets a YAML body be read at all, and it also
    // means the entity stream is spent by the time the context is asked, so the context would hand the
    // proxy nothing. `artifactRequestBodyAsJson` normalizes a JSON body exactly as the context did.
    //
    // A YAML instance is completed against its template, as a write of it is. Without that, its JSON
    // names none of the fields' property IRIs, and the command refused every YAML instance it was sent.
    //
    // Standalone value constraint YAML is converted with the
    // reader a create uses, and a refusal keeps the library's reason and path.
    //
    // A field, element or template is prepared as a create would prepare it. YAML is materialized through the
    // binding checks for a new use, so its effective rules come from the exact published revision the caller can
    // read. A JSON body that holds a binding is held to the same checks before it is forwarded. Without a binding,
    // both are forwarded as before.
    CedarResourceType kind = validatedResourceType(resourceType);
    String bodyForArtifactServer;
    try {
      if (kind == CedarResourceType.VALUE_CONSTRAINT) {
        bodyForArtifactServer = ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType())
            ? ValueConstraintCommandBody.yamlAsJson(requestBody)
            : artifactRequestBodyAsJson(requestBody, kind);
        // The dependency checks a create runs, so a definition this command accepts is one a create would store.
        // They only read: nothing is written to either store. A body that does not parse is left to the artifact
        // server, which refuses it as it always has.
        Response dependencyRefusal = valueConstraintDependencyRefusal(c, bodyForArtifactServer);
        if (dependencyRefusal != null) {
          return dependencyRefusal;
        }
      } else if (SchemaBindingWrite.schema(kind)) {
        boolean yaml = ArtifactYamlTranscoder.isYaml(httpHeaders.getMediaType());
        String body = yaml ? requestBody : artifactRequestBodyAsJson(requestBody, kind);
        bodyForArtifactServer = bindingWrite(c).prepare(kind, body == null ? "" : body, yaml,
            cedarConfig.getValueConstraintFeatures().isBindingWrites(), null);
      } else {
        bodyForArtifactServer = artifactRequestBodyAsJson(requestBody, kind,
            kind == CedarResourceType.INSTANCE ? templateResolverFor(c) : null);
        if (kind == CedarResourceType.INSTANCE) {
          JsonNode payload = readTreeOrMissing(bodyForArtifactServer);
          boolean composite = payload.isObject() && !payload.has("@context")
              && !payload.has(ModelNodeNames.SCHEMA_IS_BASED_ON)
              && (payload.has("instance") || payload.has("schema"));
          if (!(composite && payload.hasNonNull("schema"))) {
            JsonNode instanceObject = composite ? payload.path("instance") : payload;
            JsonNode isBasedOnNode = instanceObject.path(ModelNodeNames.SCHEMA_IS_BASED_ON);
            if (isBasedOnNode.isTextual()) {
              requireReadableBasedOnTemplate(c, isBasedOnNode.asText());
            }
          }
        }
      }
    } catch (SchemaBindingWrite.Refusal refusal) {
      return refusal.response;
    }

    try {
      ClassicHttpResponse proxyResponse = new ArtifactServiceClient(cedarConfig).post(url, c, bodyForArtifactServer);
      ProxyUtil.proxyResponseHeaders(proxyResponse, response);
      return createServiceResponse(proxyResponse);
    } catch (CedarException e) {
      throw e;
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
  }

  /**
   * The refusal a create of this value-constraint definition would give for its composite rules or its references,
   * or null. While composition is disabled a composite definition is refused. Every reference operand must identify
   * a published coded revision the caller can read, at exactly the stated version, without a cycle.
   */
  private @Nullable Response valueConstraintDependencyRefusal(CedarRequestContext c, String definitionJson) {
    JsonNode definition;
    try {
      definition = JsonMapper.STRICT_MAPPER.readTree(definitionJson);
    } catch (IOException unreadable) {
      return null;
    }
    if (definition == null || !definition.isObject()) {
      return null;
    }
    Response composition = compositionRefusal(definition, CedarErrorKey.CONTENT_NOT_VALID);
    if (composition != null) {
      return composition;
    }
    return definitionReferenceRefusal(c, definition, null, CedarErrorKey.CONTENT_NOT_VALID);
  }

  /**
   * The artifact kind a YAML body is to be read as.
   *
   * <p>The parameter is the client's, so it can name nothing at all. A kind that does not resolve is
   * left to the artifact server to refuse, as it always did, rather than answered differently here for
   * having arrived as YAML: reading the body as a template is the least surprising thing to attempt,
   * and the refusal that follows is the one a JSON body of the same request would have got.
   */
  private CedarResourceType validatedResourceType(String resourceType) {
    CedarResourceType named = CedarResourceType.forValue(resourceType == null ? "" : resourceType);
    return named == null ? CedarResourceType.TEMPLATE : named;
  }

  private Response createServiceResponse(ClassicHttpResponse proxyResponse) throws IOException {
    HttpEntity entity = proxyResponse.getEntity();
    int statusCode = proxyResponse.getCode();
    String mediaType = entity.getContentType();
    return Response.status(statusCode).type(mediaType).entity(entity.getContent()).build();
  }

}
