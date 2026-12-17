package org.metadatacenter.cedar.resource.resources;

import org.metadatacenter.error.CedarErrorReasonKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.core.SchemaArtifact;
import org.metadatacenter.artifacts.model.reader.ArtifactParseException;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintDiagnostic;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintFailure;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintResolver;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

/** One destination-authorized write. Never use a submitted revision IRI as an HTTP target. */
final class SchemaBindingWrite implements ValueConstraintResolver {
  @FunctionalInterface
  interface Source {
    @Nullable ObjectNode read(String id) throws IOException, CedarException;
  }

  private final Source source;
  private final long started = System.nanoTime();
  private static final long TIME_LIMIT = Duration.ofSeconds(12).toNanos();
  private static final int MAX_SOURCE_BYTES = 2 * 1024 * 1024;
  private int bytes;

  SchemaBindingWrite(Source source) {
    this.source = source;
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
    try {
      ObjectNode body = source.read(id.toString());
      if (body == null) return Optional.empty();
      bytes += JsonMapper.STRICT_MAPPER.writeValueAsBytes(body).length;
      if (bytes > MAX_SOURCE_BYTES || System.nanoTime() - started >= TIME_LIMIT) throw unavailable();
      if (!id.toString().equals(body.path("@id").asText())) return Optional.empty();
      return Optional.of(new JsonValueConstraintReader().readValueConstraintArtifact(body));
    } catch (IOException | CedarException e) {
      throw unavailable();
    }
  }

  private static SchemaArtifact read(CedarResourceType kind, ObjectNode node) {
    JsonArtifactReader reader = new JsonArtifactReader();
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
        return ArtifactYamlTranscoder.yamlToJsonString(input, kind, null,
            enabled ? this : id -> { throw disabled(); }, detach ? null : prior);
      }
      if (!enabled) throw disabled();
      if (!bound(json)) return input;
      SchemaArtifact request = read(kind, json);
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
        throw new Refusal(CedarResponse.status(hidden ? CedarResponseStatus.FORBIDDEN : CedarResponseStatus.BAD_REQUEST)
            .errorKey(CedarErrorKey.INVALID_DATA).errorReasonKey(CedarErrorReasonKey.fromCode(d.failure().code())).parameter("path", d.path())
            .message(hidden ? "The referenced value constraint is not available" : "Invalid field binding").build());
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
