package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpEntity;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.renderer.JsonValueConstraintRenderer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintDiagnostic;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintRules;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintRules.CodedOperand;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintRules.CodedRules;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarObjectNotFoundException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.url.MicroserviceUrlUtil;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.HttpTimeouts;
import org.metadatacenter.util.http.ValueConstraintQuery;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Evaluates a saved coded value constraint through the terminology server: the terms it admits, whether it admits one
 * term, and how the terms it admits differ from those another admits.
 *
 * <p>The terminology server evaluates rules, not saved revisions. A saved definition can reference other published
 * coded definitions, at any depth, and the terminology server reads none of them. Each reference is therefore resolved
 * here, as the exact published revision it identifies, and sent carrying the referenced rules under {@code resolved},
 * which is the self-contained form a bound field's snapshot takes. A caller who may read the definition receives only
 * the terms its dependencies admit, never their identity or metadata, so a private dependency of a readable
 * definition is evaluated without being disclosed. Resolution keeps the limits a write applies: 256 dependencies, a
 * depth of 32 and no cycle.
 */
final class ValueConstraintEvaluation {

  /** The largest page the terminology server returns. */
  static final int MAX_PAGE = 200;

  /** The most operands a resolved rule may hold once every reference carries its rules, counted across all depths. */
  static final int MAX_OPERANDS = 10_000;

  static final String NO_STORE = "no-store";

  /** The query parameters the expand and diff routes declare beyond the shared limit, offset and lang. */
  static final String QP_FILTER = "filter";
  static final String QP_COUNT = "count";
  static final String QP_ACTIVE_ONLY = "activeOnly";
  static final String QP_AGAINST = "against";

  private static final String VALUES = ModelNodeNames.VALUE_CONSTRAINTS_VALUES;
  private static final String EXCLUDE = ModelNodeNames.VALUE_CONSTRAINTS_EXCLUDE;
  private static final String RESOLVED = ModelNodeNames.VALUE_CONSTRAINTS_RESOLVED;
  private static final String INCLUDE_INACTIVE = "includeInactive";
  private static final String TYPE = "type";
  private static final Set<String> SELECTOR_KEYS = Set.of("termIri", "system", "code", "version", "codeMapping");

  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration EVALUATION_TIMEOUT = Duration.ofSeconds(60);
  private static final HttpClient TERMINOLOGY = HttpClient.newBuilder()
      .connectTimeout(CONNECT_TIMEOUT)
      .followRedirects(HttpClient.Redirect.NEVER)
      .build();

  private ValueConstraintEvaluation() {
  }

  // Reading saved revisions

  /** Reads a value-constraint revision from the artifact server, keeping at most the bytes a source may hold. */
  static ValueConstraintCommandSource.Answer read(CedarConfig config, CedarRequestContext context, String url)
      throws IOException, CedarException {
    try (ClassicHttpResponse result = new ArtifactServiceClient(config).get(url, context,
        HttpTimeouts.INTERACTIVE.withoutRedirects())) {
      HttpEntity entity = result.getEntity();
      return new ValueConstraintCommandSource.Answer(result.getCode(), entity == null ? null
          : entity.getContent().readNBytes(ValueConstraintCommandSource.MAX_BYTES + 1));
    }
  }

  /** The artifact server's address for exactly the published revision of {@code id} at {@code version}. */
  static String exactVersionUrl(MicroserviceUrlUtil urls, CedarValueConstraintId id, String version) {
    return urls.getArtifact().getArtifactTypeWithId(CedarResourceType.VALUE_CONSTRAINT, id)
        + "?" + ValueConstraintQuery.EXACT_VERSION + "=" + URLEncoder.encode(version, StandardCharsets.UTF_8);
  }

  /**
   * A resolver that reads every reference as the exact published revision a revision already read states. It never
   * reads a revision directly: evaluation names no new use, so nothing is read under the caller's permission.
   */
  static SchemaBindingWrite dependencies(String collection, ValueConstraintCommandSource.ExactFetch exact) {
    ValueConstraintCommandSource source = new ValueConstraintCommandSource(collection, id -> false,
        id -> new ValueConstraintCommandSource.Answer(404, null), exact);
    return new SchemaBindingWrite(source, source);
  }

  /**
   * The stored definition the artifact server answered with.
   *
   * @throws CedarObjectNotFoundException when the artifact server holds no such definition
   * @throws SchemaBindingWrite.Refusal 503 when the answer is not a readable definition
   */
  static ObjectNode storedDefinition(ValueConstraintCommandSource.Answer answer, String id) throws CedarException {
    if (answer.status() == 404 || answer.status() == 403) {
      throw new CedarObjectNotFoundException("No value constraint has this identifier")
          .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
          .parameter("id", id);
    }
    byte[] body = answer.body();
    if (answer.status() != 200 || body == null || body.length > ValueConstraintCommandSource.MAX_BYTES) {
      throw unreadable();
    }
    try {
      if (JsonMapper.STRICT_MAPPER.readTree(body) instanceof ObjectNode definition) {
        return definition;
      }
    } catch (IOException malformed) {
      throw unreadable();
    }
    throw unreadable();
  }

  // Resolving rules

  /**
   * The rules a stored coded definition states, with every reference, at any depth, carrying the referenced revision's
   * rules, in the {@code values}, {@code exclude} and {@code includeInactive} form the terminology server reads. A flat
   * definition is sent in the same form, which the terminology server evaluates as it does the grouped one.
   *
   * @throws SchemaBindingWrite.Refusal 400 when the definition is not coded or a reference does not resolve, 403 when
   *                                    a referenced revision is not available, 503 when one can not be read
   */
  static ObjectNode terminologyRules(ObjectNode stored, SchemaBindingWrite dependencies) {
    String datatype = stored.path(ModelNodeNames.VALUE_CONSTRAINTS).path("datatype").asText("");
    if (!"iri".equals(datatype)) {
      throw notCoded(datatype);
    }
    ValueConstraintArtifact definition;
    try {
      definition = new JsonValueConstraintReader().readValueConstraintArtifact(stored.deepCopy());
    } catch (RuntimeException unreadable) {
      throw unreadable();
    }
    if (!(definition.rules() instanceof CodedRules coded)) {
      throw notCoded(definition.datatype());
    }
    ValueConstraintRules resolved;
    try {
      dependencies.dependenciesOf(definition, Set.of());
      resolved = ValueConstraintProjection.resolveRules(coded, dependencies, ValueConstraintProjection.Limits.DEFAULT);
    } catch (SchemaBindingWrite.Refusal refusal) {
      throw refusal;
    } catch (RuntimeException e) {
      if (e instanceof ValueConstraintDiagnostic d) {
        throw SchemaBindingWrite.definitionRefusal(d, CedarErrorKey.INVALID_DATA);
      }
      throw SchemaBindingWrite.unavailable();
    }
    return render((CodedRules) resolved);
  }

  /** The terminology server's form of fully resolved coded rules. */
  static ObjectNode render(CodedRules resolved) {
    Map<String, CodedRules> byId = new HashMap<>();
    collect(resolved, byId);
    ObjectNode rendering = canonical(resolved);
    int[] budget = {MAX_OPERANDS};
    embed(rendering.path(VALUES), byId, budget);
    embed(rendering.path(EXCLUDE), byId, budget);
    return rendering;
  }

  /** Every referenced revision's resolved rules, by its identifier, which names exactly one revision. */
  private static void collect(CodedRules rules, Map<String, CodedRules> into) {
    rules.references().forEach(operand -> {
      String id = operand.reference().id().toString();
      if (!into.containsKey(id)) {
        CodedRules referenced = operand.resolved().orElseThrow(SchemaBindingWrite::unavailable);
        into.put(id, referenced);
        collect(referenced, into);
      }
    });
  }

  /**
   * The rules as a standalone definition states them, without resolved references and without the datatype: the
   * library writes each operand exactly as a bound field's snapshot writes it.
   */
  private static ObjectNode canonical(CodedRules rules) {
    ValueConstraintArtifact carrier = ValueConstraintArtifact.builder()
        .withName("Evaluated value constraint")
        .withRules(rules.withoutResolvedRules())
        .build();
    JsonNode written = new JsonValueConstraintRenderer().renderValueConstraintArtifact(carrier)
        .path(ModelNodeNames.VALUE_CONSTRAINTS);
    if (!(written instanceof ObjectNode object)) {
      throw SchemaBindingWrite.unavailable();
    }
    ObjectNode copy = object.deepCopy();
    copy.remove("datatype");
    return copy;
  }

  /** Gives every reference among the operands, and within each intersection, the rules of the revision it names. */
  private static void embed(JsonNode operands, Map<String, CodedRules> byId, int[] budget) {
    if (!operands.isArray()) return;
    for (JsonNode operand : operands) {
      if (--budget[0] < 0) {
        throw tooLarge();
      }
      if (!(operand instanceof ObjectNode object)) continue;
      String type = object.path(TYPE).asText("");
      if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_REFERENCE.equals(type)) {
        CodedRules referenced = byId.get(object.path("id").asText(""));
        if (referenced == null) {
          throw SchemaBindingWrite.unavailable();
        }
        object.set(RESOLVED, resolvedRules(referenced, byId, budget));
      } else if (ModelNodeNames.VALUE_CONSTRAINTS_OPERAND_INTERSECTION.equals(type)) {
        embed(object.path(ModelNodeNames.VALUE_CONSTRAINTS_OF), byId, budget);
      }
    }
  }

  /** A referenced revision's rules as a reference carries them: includeInactive first, then values and exclude. */
  private static ObjectNode resolvedRules(CodedRules rules, Map<String, CodedRules> byId, int[] budget) {
    ObjectNode canonical = canonical(rules);
    embed(canonical.path(VALUES), byId, budget);
    embed(canonical.path(EXCLUDE), byId, budget);
    ObjectNode resolved = JsonMapper.STRICT_MAPPER.createObjectNode();
    resolved.put(INCLUDE_INACTIVE, rules.includeInactive());
    resolved.set(VALUES, canonical.path(VALUES));
    if (canonical.has(EXCLUDE)) {
      resolved.set(EXCLUDE, canonical.path(EXCLUDE));
    }
    return resolved;
  }

  // Request parameters

  /** The page of an expansion a caller asks for, as the expand routes accept it. */
  record ExpansionQuery(@Nullable String filter, @Nullable Integer limit, @Nullable Integer count,
                        @Nullable Integer offset, @Nullable Boolean activeOnly, @Nullable String lang) {

    /**
     * The page a request asks for, from its query parameters as sent. A route that must decide something about the
     * caller first, such as whether a value constraint is open, reads its parameters as text and parses them here
     * afterwards, so a malformed value can not answer before that decision does.
     *
     * @throws SchemaBindingWrite.Refusal 400 when a number is not an integer, or activeOnly is not true or false,
     *                                    with the message the bound route gives
     */
    static ExpansionQuery parse(@Nullable String filter, @Nullable String limit, @Nullable String count,
                                @Nullable String offset, @Nullable String activeOnly, @Nullable String lang) {
      return new ExpansionQuery(filter, integer("limit", limit), integer(QP_COUNT, count), integer("offset", offset),
          trueOrFalse(QP_ACTIVE_ONLY, activeOnly), lang);
    }

    private static @Nullable Integer integer(String name, @Nullable String raw) {
      if (raw == null) {
        return null;
      }
      try {
        return Integer.valueOf(raw.trim());
      } catch (NumberFormatException e) {
        throw new SchemaBindingWrite.Refusal(invalidParameter(name, "The query parameter " + name
            + " must be an integer from " + Integer.MIN_VALUE + " to " + Integer.MAX_VALUE));
      }
    }

    private static @Nullable Boolean trueOrFalse(String name, @Nullable String raw) {
      if (raw == null) {
        return null;
      }
      if ("true".equalsIgnoreCase(raw)) {
        return Boolean.TRUE;
      }
      if ("false".equalsIgnoreCase(raw)) {
        return Boolean.FALSE;
      }
      throw new SchemaBindingWrite.Refusal(invalidParameter(name, "The query parameter " + name
          + " must be true or false"));
    }

    /** The refusal of a page the terminology server would refuse, or null. */
    @Nullable Response refusal() {
      if (limit != null && (limit < 1 || limit > MAX_PAGE)) {
        return invalidParameter("limit", "limit must be an integer from 1 to " + MAX_PAGE);
      }
      if (count != null && (count < 1 || count > MAX_PAGE)) {
        return invalidParameter("count", "count must be an integer from 1 to " + MAX_PAGE);
      }
      if (limit != null && count != null && !limit.equals(count)) {
        return invalidParameter("count", "limit and count name the same bound, so a request that sends both must "
            + "give them the same value");
      }
      if (offset != null && offset < 0) {
        return invalidParameter("offset", "offset must be a nonnegative integer");
      }
      return null;
    }

    /** The terminology server's expansion request for these rules, carrying only the parameters the caller sent. */
    ObjectNode request(ObjectNode rules) {
      ObjectNode body = JsonMapper.STRICT_MAPPER.createObjectNode();
      body.set("valueConstraints", rules);
      if (filter != null) body.put("filter", filter);
      if (limit != null) body.put("limit", limit);
      if (count != null) body.put("count", count);
      if (offset != null) body.put("offset", offset);
      if (activeOnly != null) body.put("activeOnly", activeOnly);
      if (lang != null && !lang.isBlank()) body.put("lang", lang);
      return body;
    }
  }

  /** The terminology server's diff request: {@code before} is the comparison target, {@code after} the subject. */
  static ObjectNode diffRequest(ObjectNode before, ObjectNode after, @Nullable String lang) {
    ObjectNode body = JsonMapper.STRICT_MAPPER.createObjectNode();
    body.set("before", before);
    body.set("after", after);
    if (lang != null && !lang.isBlank()) body.put("lang", lang);
    return body;
  }

  /**
   * The term a validate-term body identifies: {@code termIri} alone, or {@code system} and {@code code} with an
   * optional {@code version} and an optional {@code codeMapping}. A code mapping is the value an earlier answer
   * reported, sent back to resolve the code under the same mapping; the terminology server checks its content.
   *
   * @throws SchemaBindingWrite.Refusal 400 when the body is not exactly one of those selectors
   */
  static ObjectNode termSelector(@Nullable String body) {
    JsonNode tree;
    try {
      tree = body == null || body.isBlank() ? null : JsonMapper.STRICT_MAPPER.readTree(body);
    } catch (IOException malformed) {
      throw new SchemaBindingWrite.Refusal(CedarResponse.badRequest()
          .errorKey(CedarErrorKey.MALFORMED_JSON_REQUEST_BODY)
          .message("The request body is not JSON")
          .build());
    }
    if (!(tree instanceof ObjectNode selector)) {
      throw invalidSelector("The request body must be an object holding termIri, or system and code");
    }
    for (Iterator<String> names = selector.fieldNames(); names.hasNext(); ) {
      String name = names.next();
      if (!SELECTOR_KEYS.contains(name)) {
        throw invalidSelector("Unknown key " + name
            + ". Send termIri, or system and code with an optional version and codeMapping");
      }
    }
    if (selector.has("termIri")) {
      if (selector.has("system") || selector.has("code") || selector.has("version") || selector.has("codeMapping")) {
        throw invalidSelector("Send either termIri, or system and code, not both");
      }
      requireText(selector, "termIri");
      return selector;
    }
    if (!selector.has("system") || !selector.has("code")) {
      throw invalidSelector("Send termIri, or system and code with an optional version");
    }
    requireText(selector, "system");
    requireText(selector, "code");
    if (selector.has("version")) {
      requireText(selector, "version");
    }
    if (selector.has("codeMapping") && !selector.get("codeMapping").isTextual()
        && !selector.get("codeMapping").isObject()) {
      throw invalidSelector("codeMapping must be the identifier of a code mapping or the whole value");
    }
    return selector;
  }

  /** The terminology server's verification request: the caller's term and the resolved rules. */
  static ObjectNode verificationRequest(ObjectNode selector, ObjectNode rules) {
    ObjectNode body = selector.deepCopy();
    body.set("valueConstraints", rules);
    return body;
  }

  private static void requireText(ObjectNode selector, String key) {
    JsonNode value = selector.path(key);
    if (!value.isTextual() || value.textValue().isBlank()) {
      throw invalidSelector(key + " must be a nonblank string");
    }
  }

  // The terminology server

  /**
   * Posts the request to the terminology server's route and relays its answer. A 200 or 400 answer is relayed as it
   * is, and any other answer, or none, is a 503. The terminology routes are anonymous, so no credential is sent.
   */
  static Response evaluate(CedarConfig config, String route, ObjectNode request) {
    String base = config.getServers().getTerminology().getBase();
    URI target = URI.create((base.endsWith("/") ? base : base + "/") + route);
    try {
      HttpRequest post = HttpRequest.newBuilder(target)
          .timeout(EVALUATION_TIMEOUT)
          .header("Content-Type", MediaType.APPLICATION_JSON)
          .header("Accept", MediaType.APPLICATION_JSON)
          .POST(HttpRequest.BodyPublishers.ofByteArray(JsonMapper.STRICT_MAPPER.writeValueAsBytes(request)))
          .build();
      HttpResponse<byte[]> answer = TERMINOLOGY.send(post, HttpResponse.BodyHandlers.ofByteArray());
      int status = answer.statusCode();
      if ((status == 200 || status == 400) && JsonMapper.STRICT_MAPPER.readTree(answer.body()) instanceof ObjectNode) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(answer.body())
            .header("Cache-Control", NO_STORE).build();
      }
      return terminologyUnavailable();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return terminologyUnavailable();
    } catch (IOException | RuntimeException e) {
      return terminologyUnavailable();
    }
  }

  static Response terminologyUnavailable() {
    return CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
        .errorKey(CedarErrorKey.UPSTREAM_SERVER_ERROR)
        .message("The terminology server is unavailable")
        .header("Cache-Control", NO_STORE)
        .build();
  }

  // Refusals

  static Response invalidParameter(String name, String message) {
    return CedarResponse.badRequest()
        .errorKey(CedarErrorKey.INVALID_INPUT)
        .parameter("name", name)
        .message(message)
        .build();
  }

  private static SchemaBindingWrite.Refusal invalidSelector(String message) {
    return new SchemaBindingWrite.Refusal(CedarResponse.badRequest()
        .errorKey(CedarErrorKey.INVALID_INPUT)
        .message(message)
        .build());
  }

  private static SchemaBindingWrite.Refusal notCoded(String datatype) {
    return new SchemaBindingWrite.Refusal(CedarResponse.badRequest()
        .errorKey(CedarErrorKey.INVALID_INPUT)
        .errorReasonKey(CedarErrorReasonKey.INCOMPATIBLE_DATATYPE)
        .parameter("datatype", datatype)
        .message("Expansion, comparison and term validation apply only to coded value constraints, whose datatype "
            + "is iri")
        .build());
  }

  private static SchemaBindingWrite.Refusal tooLarge() {
    return new SchemaBindingWrite.Refusal(CedarResponse.badRequest()
        .errorKey(CedarErrorKey.INVALID_DATA)
        .errorReasonKey(CedarErrorReasonKey.DEPENDENCY_LIMIT)
        .message("The value constraint's references hold more than " + MAX_OPERANDS + " operands once resolved")
        .build());
  }

  static SchemaBindingWrite.Refusal unreadable() {
    return new SchemaBindingWrite.Refusal(CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE)
        .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND)
        .message("The value constraint could not be read")
        .build());
  }
}
