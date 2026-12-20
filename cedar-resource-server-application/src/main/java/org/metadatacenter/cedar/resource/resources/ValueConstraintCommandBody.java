package org.metadatacenter.cedar.resource.resources;

import org.metadatacenter.error.CedarErrorReasonKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.MediaType;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.core.SchemaArtifact;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.renderer.JsonValueConstraintRenderer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintDiagnostic;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/**
 * Reading and rendering for the non-persisting value-constraint commands.
 *
 * <p>A standalone value constraint is read with the same reader and rendered with the same renderer as a
 * stored one, so a conversion can never accept a document that a create would refuse, and it never drops
 * a key. Every refusal is a {@link SchemaBindingWrite.Refusal} carrying the CEDAR error envelope, with the
 * library's stable failure code as {@code errorReasonKey} and the offending location as {@code path} where the
 * library supplies one.
 */
final class ValueConstraintCommandBody {

  /** The representations a conversion of a value constraint can produce. */
  enum Output { JSONLD, JSON, YAML, COMPACT_YAML }

  static final String YAML_TYPE = "value-constraint";

  private ValueConstraintCommandBody() {
  }

  /** Whether a JSON body identifies itself as a standalone value constraint by its {@code @type}. */
  static boolean isValueConstraint(@Nullable JsonNode body) {
    return body != null && hasType(body, CedarResourceType.AtType.VALUE_CONSTRAINT);
  }

  /**
   * The schema-artifact kind a JSON body identifies by its {@code @type}: a field, including a static field, an
   * element or a template. Null for anything else, including a value constraint and an instance.
   */
  static @Nullable CedarResourceType schemaKind(@Nullable JsonNode body) {
    if (body == null || !body.isObject()) return null;
    if (hasType(body, CedarResourceType.AtType.FIELD) || hasType(body, CedarResourceType.AtType.STATIC_FIELD)) {
      return CedarResourceType.FIELD;
    }
    if (hasType(body, CedarResourceType.AtType.ELEMENT)) return CedarResourceType.ELEMENT;
    if (hasType(body, CedarResourceType.AtType.TEMPLATE)) return CedarResourceType.TEMPLATE;
    return null;
  }

  private static boolean hasType(JsonNode body, String atType) {
    JsonNode type = body.path("@type");
    if (type.isTextual()) return atType.equals(type.asText());
    if (type.isArray()) {
      for (JsonNode entry : type) {
        if (entry.isTextual() && atType.equals(entry.asText())) return true;
      }
    }
    return false;
  }

  /** Whether a YAML body is a standalone value constraint. A body that is not YAML at all is refused. */
  static boolean isValueConstraintYaml(String yaml) {
    try {
      Map<String, Object> document = ArtifactSourceParser.yaml(yaml == null ? "" : yaml);
      return document != null && YAML_TYPE.equals(document.get("type"));
    } catch (IOException | RuntimeException e) {
      throw unreadable(e, "The YAML request body could not be read");
    }
  }

  /**
   * The JSON a full or minimal YAML value constraint is stored as. The compact form is refused because it
   * omits the system-recorded keys a stored definition carries.
   */
  static String yamlAsJson(String yaml) {
    try {
      return ArtifactYamlTranscoder.yamlToJsonString(yaml == null ? "" : yaml, CedarResourceType.VALUE_CONSTRAINT);
    } catch (ArtifactYamlTranscoder.CompactYamlBodyException e) {
      String detail = e.getMessage();
      throw refusal(CedarResponseStatus.BAD_REQUEST, "compactBody", null, detail == null || detail.isEmpty()
          ? "Send the value constraint in full or minimal YAML form." : detail);
    } catch (IOException | RuntimeException e) {
      throw unreadable(e, "There was an error converting the YAML request body to JSON");
    }
  }

  /** A JSON value constraint read into the model and rendered again, which refuses anything the model refuses. */
  static ObjectNode normalized(ObjectNode json) {
    try {
      return new JsonValueConstraintRenderer().renderValueConstraintArtifact(
          new JsonValueConstraintReader().readValueConstraintArtifact(json));
    } catch (RuntimeException e) {
      throw unreadable(e, "The value constraint could not be read");
    }
  }

  /** The YAML form of a normalized value constraint, full or compact. */
  static String yaml(ObjectNode json, boolean compact) {
    try {
      return ArtifactYamlTranscoder.jsonToYaml(json, CedarResourceType.VALUE_CONSTRAINT, compact);
    } catch (RuntimeException e) {
      throw unreadable(e, "The value constraint has no YAML form");
    }
  }

  /**
   * The output a conversion of a value constraint produces. The format parameter takes precedence over the
   * Accept header, as on reads. Without either, the output is JSON-LD, the conversion route's default. A value
   * constraint has no RDF form, as on reads, and the compact form exists only in YAML.
   */
  static Output output(Optional<String> format, Optional<Boolean> compact, Optional<MediaType> negotiated) {
    boolean compactYaml = compact != null && compact.isPresent() && compact.get();
    Output output;
    String requested = format == null ? null : format.filter(value -> !value.isEmpty()).orElse(null);
    if (requested != null) {
      output = switch (requested) {
        case "jsonld" -> Output.JSONLD;
        case "json" -> Output.JSON;
        case "yaml" -> Output.YAML;
        case "rdf-nquad" -> throw new SchemaBindingWrite.Refusal(CedarResponse.notAcceptable()
            .errorKey(CedarErrorKey.INVALID_DATA).errorReasonKey(CedarErrorReasonKey.NO_RDF_FORM)
            .message("A value constraint has no RDF representation. Request jsonld, json or yaml.").build());
        default -> throw new SchemaBindingWrite.Refusal(CedarResponse.badRequest()
            .errorKey(CedarErrorKey.UNKNOWN_INSTANCE_OUTPUT_FORMAT).parameter("expectedFormats", "jsonld, json, yaml")
            .message("Unknown requested output format").build());
      };
    } else if (negotiated == null || negotiated.isEmpty()) {
      throw new SchemaBindingWrite.Refusal(CedarResponse.notAcceptable()
          .message("None of the media types in the Accept header can be produced")
          .parameter("allowed media types", "[application/json, application/x-yaml, application/yaml]").build());
    } else {
      output = ArtifactYamlTranscoder.isYaml(negotiated.get()) ? Output.YAML : Output.JSONLD;
    }
    if (compactYaml) {
      if (output != Output.YAML) {
        throw refusal(CedarResponseStatus.BAD_REQUEST, "compactNeedsYaml", null,
            "The compact form exists only in YAML; request format=yaml or omit compact");
      }
      return Output.COMPACT_YAML;
    }
    return output;
  }

  /**
   * Refuses a field, element or template whose bindings lack their effective rules. Its executable forms need
   * the dependency, and a conversion must not emit a field that looks unconstrained.
   */
  static void requireResolved(CedarResourceType kind, ObjectNode json) {
    try {
      JsonArtifactReader reader = new JsonArtifactReader();
      SchemaArtifact artifact = switch (kind) {
        case FIELD -> reader.readFieldSchemaArtifact(json);
        case ELEMENT -> reader.readElementSchemaArtifact(json);
        case TEMPLATE -> reader.readTemplateSchemaArtifact(json);
        default -> throw new IllegalArgumentException("A field, element or template was expected");
      };
      ValueConstraintProjection.requireResolved(artifact);
    } catch (RuntimeException e) {
      throw unreadable(e, "The field binding or schema could not be read");
    }
  }

  /** The refusal for a bound schema whose kind its {@code @type} does not identify. */
  static SchemaBindingWrite.Refusal unidentifiedBoundSchema() {
    return refusal(CedarResponseStatus.BAD_REQUEST, "unidentifiedBoundSchema", null,
        "A document holding a value-constraint binding must identify itself as a field, element or template");
  }

  /** The refusal of a YAML conversion of anything but a standalone value constraint. */
  static SchemaBindingWrite.Refusal unsupportedYamlConversion() {
    return new SchemaBindingWrite.Refusal(CedarResponse.unsupportedMediaType()
        .errorKey(CedarErrorKey.INVALID_DATA).errorReasonKey(CedarErrorReasonKey.YAML_CONVERSION_UNSUPPORTED)
        .message("A YAML body can be converted only when it is a value constraint; send other artifacts as JSON")
        .build());
  }

  /**
   * A refusal for a body that could not be read. A diagnostic of the value-constraint model keeps its code and
   * path; anything else gets the generic message.
   */
  static SchemaBindingWrite.Refusal unreadable(Throwable failure, String message) {
    if (failure instanceof SchemaBindingWrite.Refusal refusal) return refusal;
    ValueConstraintDiagnostic diagnostic = diagnostic(failure);
    if (diagnostic != null) {
      String detail = ((Throwable) diagnostic).getMessage();
      return refusal(CedarResponseStatus.BAD_REQUEST, diagnostic.failure().code(), diagnostic.path(),
          detail == null || detail.isEmpty() ? "Invalid value constraint" : detail);
    }
    return refusal(CedarResponseStatus.BAD_REQUEST, null, null, message);
  }

  /** The first value-constraint diagnostic in a cause chain, which the readers can wrap. */
  static @Nullable ValueConstraintDiagnostic diagnostic(@Nullable Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; current != null && depth < 16; depth++, current = current.getCause()) {
      if (current instanceof ValueConstraintDiagnostic diagnostic) return diagnostic;
    }
    return null;
  }

  static SchemaBindingWrite.Refusal refusal(CedarResponseStatus status, @Nullable String reason,
                                            @Nullable String path, String message) {
    var builder = CedarResponse.status(status).errorKey(CedarErrorKey.INVALID_DATA).message(message);
    if (reason != null) builder.errorReasonKey(CedarErrorReasonKey.fromCode(reason));
    if (path != null) builder.parameter("path", path);
    return new SchemaBindingWrite.Refusal(builder.build());
  }

  /** Parses a JSON body, refusing one that is not JSON. */
  static JsonNode json(@Nullable String body) {
    if (body == null || body.isBlank()) {
      throw refusal(CedarResponseStatus.BAD_REQUEST, null, null, "The request body is required");
    }
    try {
      return JsonMapper.STRICT_MAPPER.readTree(body);
    } catch (IOException e) {
      throw refusal(CedarResponseStatus.BAD_REQUEST, null, null, "There was an error deserializing the request body");
    }
  }
}
