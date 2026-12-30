package org.metadatacenter.cedar.resource.resources;

import org.metadatacenter.error.CedarErrorReasonKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.core.ChildSchemaArtifact;
import org.metadatacenter.artifacts.model.core.FieldSchemaArtifact;
import org.metadatacenter.artifacts.model.core.ParentSchemaArtifact;
import org.metadatacenter.artifacts.model.core.SchemaArtifact;
import org.metadatacenter.artifacts.model.reader.ArtifactParseException;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.reader.YamlArtifactReader;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintDiagnostic;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintException;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintFailure;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintResolver;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintRules;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One destination-authorized write. Never use a submitted revision IRI as an HTTP target.
 *
 * <p>A revision the write names directly, as a new binding or a new reference operand, is read under the caller, so
 * a write can use only what the caller may read. A coded revision can reference others, which can reference others
 * in turn. Each such transitive dependency is read as the exact published revision a revision already read states,
 * without the caller's permission: the published parent the caller can read already carries those rules, and its
 * bound fields embed them. A revision the write keeps unchanged from the stored document is read the same way, since
 * it was authorized when it was first written.
 */
final class SchemaBindingWrite implements ValueConstraintResolver {
  @FunctionalInterface
  interface Source {
    @Nullable ObjectNode read(String id) throws IOException, CedarException;
  }

  /** Reads exactly the published revision with this identifier and version, or null when there is none. */
  @FunctionalInterface
  interface PublishedSource {
    @Nullable ObjectNode read(String id, String version) throws IOException, CedarException;
  }

  private static final String RULES = "/" + ModelNodeNames.VALUE_CONSTRAINTS;

  private final Source source;
  private final @Nullable PublishedSource published;
  private final long started = System.nanoTime();
  private static final long TIME_LIMIT = Duration.ofSeconds(12).toNanos();
  private static final int MAX_SOURCE_BYTES = 2 * 1024 * 1024;
  private int bytes;
  /** For each revision a revision already read references, the version it states. */
  private final Map<String, String> referenced = new HashMap<>();
  /** The revisions the write names directly and the caller must be able to read; null when that is every revision. */
  private @Nullable Set<String> callerReads;
  /** The definition being written, which no chain of references may reach. */
  private @Nullable String self;

  SchemaBindingWrite(Source source) {
    this(source, null);
  }

  SchemaBindingWrite(Source source, @Nullable PublishedSource published) {
    this.source = source;
    this.published = published;
  }

  static boolean schema(CedarResourceType type) {
    return type == CedarResourceType.FIELD || type == CedarResourceType.ELEMENT || type == CedarResourceType.TEMPLATE;
  }

  static boolean bound(@Nullable JsonNode node) {
    if (node == null || !node.isObject()) return false;
    if (node.has("_valueConstraintRef")) return true;
    if (node.has("items") && bound(node.path("items"))) return true;
    for (JsonNode child : node.path("properties")) if (bound(child)) return true;
    return false;
  }

  @Override public Optional<ValueConstraintArtifact> lookup(URI id) {
    if (System.nanoTime() - started >= TIME_LIMIT) throw unavailable();
    String key = id.toString();
    if (key.equals(self)) {
      throw new ValueConstraintException(ValueConstraintFailure.DEPENDENCY_CYCLE,
          "a value constraint it references refers, through others, back to it", "/");
    }
    try {
      // A transitive dependency stated by an already-read revision (and not named directly by the write)
      // is read as its pinned published revision without requiring the caller's read permission.
      PublishedSource trustedSource = published;
      String pinnedVersion = (callerReads != null && !callerReads.contains(key)) ? referenced.get(key) : null;
      ObjectNode body = (trustedSource != null && pinnedVersion != null)
          ? trustedSource.read(key, pinnedVersion)
          : source.read(key);
      if (body == null) return Optional.empty();
      bytes += JsonMapper.STRICT_MAPPER.writeValueAsBytes(body).length;
      if (bytes > MAX_SOURCE_BYTES || System.nanoTime() - started >= TIME_LIMIT) throw unavailable();
      if (!key.equals(body.path("@id").asText())) return Optional.empty();
      ValueConstraintArtifact revision = new JsonValueConstraintReader().readValueConstraintArtifact(body);
      note(revision.rules());
      return Optional.of(revision);
    } catch (IOException | CedarException e) {
      throw unavailable();
    }
  }

  /** Records the references the rules state, so their exact published revisions can be read in turn. */
  private void note(ValueConstraintRules rules) {
    if (rules instanceof ValueConstraintRules.CodedRules coded) {
      coded.references().forEach(operand -> referenced.putIfAbsent(operand.reference().id().toString(),
          operand.reference().version().toString()));
    }
  }

  /**
   * The identifiers of the bindings a schema write adds or changes. A new document, or a detach, makes every binding
   * a new use. An update keeps the bindings the library recognizes as retained.
   */
  static Set<String> newBindingUses(SchemaArtifact request, @Nullable SchemaArtifact prior) {
    Set<String> ids = new HashSet<>();
    if (prior == null) {
      ValueConstraintProjection.references(request).forEach(reference -> ids.add(reference.id().toString()));
      return ids;
    }
    Map<String, FieldSchemaArtifact> occurrences = new LinkedHashMap<>();
    collectOccurrences(request, "/", occurrences);
    for (String path : ValueConstraintProjection.requireRetainedBindings(prior, request)) {
      FieldSchemaArtifact field = occurrences.get(path);
      if (field == null) {
        // A path this walk does not know: treat every binding as new rather than trust one by mistake.
        return newBindingUses(request, null);
      }
      field.valueConstraintBinding().ifPresent(binding -> ids.add(binding.reference().id().toString()));
    }
    return ids;
  }

  /** Every field occurrence, keyed by the path the library uses for it. */
  private static void collectOccurrences(SchemaArtifact artifact, String path, Map<String, FieldSchemaArtifact> into) {
    switch (artifact) {
      case FieldSchemaArtifact field -> into.put(path, field);
      case ParentSchemaArtifact parent -> {
        for (Map.Entry<String, ChildSchemaArtifact> child : parent.getChildSchemas().entrySet()) {
          collectOccurrences(child.getValue(),
              path + "children/" + child.getKey().replace("~", "~0").replace("/", "~1") + "/", into);
        }
      }
      default -> { }
    }
  }

  /**
   * The identifiers of the reference operands a definition states that its stored revision does not state at the
   * same version. Every reference of a new definition is a new use.
   */
  static Set<String> newReferenceUses(JsonNode definition, @Nullable JsonNode stored) {
    Set<String> before = new HashSet<>();
    if (stored != null) {
      collectReferences(stored.path(ModelNodeNames.VALUE_CONSTRAINTS), (id, version) -> before.add(id + " " + version));
    }
    Set<String> ids = new HashSet<>();
    collectReferences(definition.path(ModelNodeNames.VALUE_CONSTRAINTS), (id, version) -> {
      if (!before.contains(id + " " + version)) ids.add(id);
    });
    return ids;
  }

  @FunctionalInterface
  private interface ReferenceVisitor {
    void visit(String id, String version);
  }

  private static void collectReferences(JsonNode node, ReferenceVisitor visitor) {
    if (node.isObject()) {
      if ("reference".equals(node.path("type").asText(null))) {
        visitor.visit(node.path("id").asText(""), node.path("version").asText(""));
        return;
      }
      for (JsonNode child : node) collectReferences(child, visitor);
    } else if (node.isArray()) {
      for (JsonNode child : node) collectReferences(child, visitor);
    }
  }

  /**
   * Refuses a value-constraint definition whose reference operands do not resolve, at any depth, to the exact
   * published coded revisions they identify, without a cycle and within the resolution limits. A definition without
   * a reference passes unread.
   *
   * @param callerReads the operands the write adds, which the caller must be able to read; every other operand is
   *                    one the stored revision already states
   * @throws Refusal 403 when a revision the caller names is not available to it, 400 when a reference does not
   *                 resolve, 503 when the revisions can not be read
   */
  void verifyDefinition(JsonNode document, CedarErrorKey errorKey, Set<String> callerReads) {
    if (!ValueConstraintCopy.hasReferenceOperand(document) || !(document instanceof ObjectNode object)) return;
    ValueConstraintArtifact definition;
    try {
      definition = new JsonValueConstraintReader().readValueConstraintArtifact(object.deepCopy());
    } catch (RuntimeException unreadable) {
      // The artifact server reads the document again and states what is wrong with it.
      return;
    }
    try {
      dependenciesOf(definition, callerReads);
      ValueConstraintProjection.resolveRules(definition.rules(), this, ValueConstraintProjection.Limits.DEFAULT);
    } catch (Refusal e) {
      throw e;
    } catch (RuntimeException e) {
      if (e instanceof ValueConstraintDiagnostic d) throw definitionRefusal(d, errorKey);
      throw unavailable();
    }
  }

  /**
   * This write, prepared to resolve the definition's references: each operand in {@code callerReads} under the
   * caller and every other as the exact published revision the definition states.
   */
  SchemaBindingWrite dependenciesOf(ValueConstraintArtifact definition, Set<String> callerReads) {
    begin(Set.copyOf(callerReads), definition.jsonLdId().map(URI::toString).orElse(null));
    note(definition.rules());
    return this;
  }

  /** Starts a resolution: nothing a previous one read decides what this one may read without the caller. */
  private void begin(@Nullable Set<String> callerReads, @Nullable String self) {
    referenced.clear();
    this.callerReads = callerReads;
    this.self = self;
  }

  /** The refusal of a definition whose references do not resolve, located in the definition's document. */
  static Refusal definitionRefusal(ValueConstraintDiagnostic d, CedarErrorKey errorKey) {
    boolean hidden = d.failure() == ValueConstraintFailure.DEPENDENCY_UNAVAILABLE;
    String path = d.path().startsWith(RULES) ? d.path() : RULES + (d.path().equals("/") ? "" : d.path());
    CedarResponse.CedarResponseBuilder refusal = CedarResponse.status(hidden ? CedarResponseStatus.FORBIDDEN
            : CedarResponseStatus.BAD_REQUEST)
        .errorKey(errorKey).errorReasonKey(reason(d.failure())).parameter("path", path)
        .message(hidden ? "The referenced value constraint is not available" : "Invalid value constraint reference");
    if (d.failure() == ValueConstraintFailure.DEPENDENCY_CYCLE) refusal.parameter("failure", d.failure().code());
    return new Refusal(refusal.build());
  }

  /** A cycle is an invalid rule: the reason vocabulary has no code of its own for it. */
  private static CedarErrorReasonKey reason(ValueConstraintFailure failure) {
    return failure == ValueConstraintFailure.DEPENDENCY_CYCLE ? CedarErrorReasonKey.INVALID_RULE
        : CedarErrorReasonKey.fromCode(failure.code());
  }

  private static SchemaArtifact read(CedarResourceType kind, ObjectNode node) {
    JsonArtifactReader reader = JsonArtifactReader.forAuthoring();
    return switch (kind) {
      case FIELD -> reader.readFieldSchemaArtifact(node);
      case ELEMENT -> reader.readElementSchemaArtifact(node);
      case TEMPLATE -> reader.readTemplateSchemaArtifact(node);
      default -> throw new IllegalArgumentException("A field, element or template was expected");
    };
  }

  /** Preserve JSON as submitted. Only YAML needs a projection built before ordinary write validation. */
  String prepare(CedarResourceType kind, String input, boolean yaml, boolean enabled,
                 @Nullable ObjectNode stored) {
    return prepare(kind, input, yaml, enabled, stored, false);
  }

  String prepare(CedarResourceType kind, String input, boolean yaml, boolean enabled,
                 @Nullable ObjectNode stored, boolean detach) {
    try {
      ObjectNode json = null;
      if (!yaml) {
        JsonNode tree = JsonMapper.STRICT_MAPPER.readTree(input);
        if (!(tree instanceof ObjectNode body) || (!bound(body) && !(detach && stored != null && bound(stored)))) {
          return input;
        }
        json = body;
      }
      SchemaArtifact prior = stored != null && bound(stored) ? read(kind, stored) : null;
      // Only a YAML body leaves no parsed JSON object.
      if (json == null) {
        if (detach && prior != null && !enabled) throw disabled();
        begin(yamlBindingUses(kind, input, detach ? null : prior), null);
        return ArtifactYamlTranscoder.yamlToJsonString(input, kind, null,
            enabled ? this : id -> { throw disabled(); }, detach ? null : prior);
      }
      if (!enabled) throw disabled();
      if (!bound(json)) return input;
      SchemaArtifact request = read(kind, json);
      begin(newBindingUses(request, prior == null || detach ? null : prior), null);
      if (prior == null || detach) ValueConstraintProjection.resolve(request, this);
      else ValueConstraintProjection.resolveForUpdate(request, prior, this);
      return input;
    } catch (Refusal e) {
      throw e;
    } catch (ArtifactYamlTranscoder.CompactYamlBodyException e) {
      throw new Refusal(CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA).message(e.getMessage()).build());
    } catch (IOException | RuntimeException e) {
      if (e instanceof ValueConstraintDiagnostic d) {
        boolean hidden = d.failure() == ValueConstraintFailure.DEPENDENCY_UNAVAILABLE;
        CedarResponse.CedarResponseBuilder refusal = CedarResponse.status(hidden ? CedarResponseStatus.FORBIDDEN
                : CedarResponseStatus.BAD_REQUEST)
            .errorKey(CedarErrorKey.INVALID_DATA).errorReasonKey(reason(d.failure())).parameter("path", d.path())
            .message(hidden ? "The referenced value constraint is not available" : "Invalid field binding");
        if (d.failure() == ValueConstraintFailure.DEPENDENCY_CYCLE) refusal.parameter("failure", d.failure().code());
        throw new Refusal(refusal.build());
      }
      // The ordinary YAML reader names the offending key and how to fix it. Binding diagnostics
      // above may concern an inaccessible source and must keep their separate, redacted response.
      if (yaml && e instanceof ArtifactParseException parse) {
        throw new Refusal(CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA)
            .message(parse.getMessage()).build());
      }
      throw new Refusal(CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA)
          .message(yaml ? "There was an error converting the YAML request body to JSON"
              : "The field binding or schema could not be read").build());
    }
  }

  /**
   * The bindings a YAML body adds or changes, read as the transcoder will read it, or null when the body can not be
   * read. The transcoder then reads it again and reports what is wrong with it.
   */
  private static @Nullable Set<String> yamlBindingUses(CedarResourceType kind, String input,
                                                       @Nullable SchemaArtifact prior) {
    try {
      LinkedHashMap<String, Object> source = ArtifactSourceParser.yaml(input);
      YamlArtifactReader reader = new YamlArtifactReader(source.get("id") == null);
      SchemaArtifact request = switch (kind) {
        case FIELD -> reader.readFieldSchemaArtifact(source);
        case ELEMENT -> reader.readElementSchemaArtifact(source);
        case TEMPLATE -> reader.readTemplateSchemaArtifact(source);
        default -> throw new IllegalArgumentException("A field, element or template was expected");
      };
      return newBindingUses(request, prior);
    } catch (IOException | RuntimeException unreadable) {
      return null;
    }
  }

  static Refusal disabled() {
    return new Refusal(CedarResponse.status(CedarResponseStatus.FORBIDDEN).errorKey(CedarErrorKey.INVALID_DATA)
        .errorReasonKey(CedarErrorReasonKey.BINDING_WRITES_DISABLED).message("Value constraint binding writes are disabled").build());
  }

  static Refusal unavailable() {
    return new Refusal(CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE).errorKey(CedarErrorKey.INVALID_DATA)
        .errorReasonKey(CedarErrorReasonKey.BINDING_VERIFICATION_UNAVAILABLE).message("Could not verify a value constraint").build());
  }

  static final class Refusal extends RuntimeException {
    final transient Response response;
    Refusal(Response response) { this.response = response; }
  }
}
