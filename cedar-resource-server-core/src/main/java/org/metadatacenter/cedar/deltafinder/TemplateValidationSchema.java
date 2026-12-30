package org.metadatacenter.cedar.deltafinder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The part of a template's JSON document that decides which instances are valid, reduced to a form in which two
 * documents that accept the same instances for the same reasons are equal.
 *
 * <p>{@link DeltaFinder} compares templates after the artifact library has read them. The reader gives an older
 * JSON Schema shape and the current one the same model, so a save that rewrites the older shape is no change to
 * it. The instances are validated against the document, though, and the rewritten document may refuse a value the
 * stored one accepted. This form keeps what the reader hides: every JSON Schema keyword, and the datatype and
 * granularity a field states or omits.
 *
 * <p>It leaves out what a save assigns or a person only reads: identifiers, provenance, names, lifecycle
 * properties and presentation. It also leaves out the remaining value constraints, which DeltaFinder compares by
 * meaning. A keyword this class does not know stays in, so an unfamiliar difference counts as a change.
 */
final class TemplateValidationSchema {

  private static final String UI = "_ui";
  private static final String VALUE_CONSTRAINTS = "_valueConstraints";
  private static final String PROPERTIES = "properties";

  /** What the artifact server and the editors write about an artifact, none of which judges an instance. */
  private static final List<String> NOT_VALIDATING = List.of("_id", "@id", "@context", "$schema", "title",
      "description", "schema:name", "schema:description", "schema:identifier", "schema:schemaVersion", "pav:version",
      "bibo:status", "pav:derivedFrom", "pav:previousVersion", "pav:createdOn", "pav:createdBy", "pav:lastUpdatedOn",
      "oslc:modifiedBy", "_annotations", "skos:prefLabel", "skos:altLabel", UI, VALUE_CONSTRAINTS,
      "_valueConstraintRef");

  /** Keywords whose value is a set, where neither order nor repetition means anything. */
  private static final List<String> SETS = List.of("required", "enum", "type");

  private static final String EFFECTIVE_DATATYPES = "effectiveDatatypes";

  private TemplateValidationSchema() {
  }

  static boolean sameValidation(JsonNode before, JsonNode after) {
    return artifact(before, false).equals(artifact(after, false));
  }

  /**
   * As {@link #sameValidation}, with the value constraints and the presentation compared as written. It serves a
   * document the artifact library cannot read, whose constraints DeltaFinder therefore cannot compare.
   */
  static boolean sameDefinition(JsonNode before, JsonNode after) {
    return artifact(before, true).equals(artifact(after, true));
  }

  private static JsonNode artifact(JsonNode artifact, boolean constraintsAsWritten) {
    if (!(artifact instanceof ObjectNode)) {
      return artifact;
    }
    ObjectNode kept = artifact.deepCopy();
    kept.remove(NOT_VALIDATING);
    if (constraintsAsWritten) {
      for (String key : List.of(UI, VALUE_CONSTRAINTS)) {
        if (artifact.has(key)) {
          kept.set(key, artifact.get(key));
        }
      }
    }
    ObjectNode shape = schema(kept, constraintsAsWritten);
    ObjectNode datatypes = datatypes(artifact);
    if (!datatypes.isEmpty()) {
      shape.set(EFFECTIVE_DATATYPES, datatypes);
    }
    return shape;
  }

  /**
   * The settings the reader supplies a default for. The validator checks a stored value against the datatype only
   * when the document states one.
   */
  private static ObjectNode datatypes(JsonNode artifact) {
    ObjectNode stated = JsonNodeFactory.instance.objectNode();
    JsonNode constraints = artifact.path(VALUE_CONSTRAINTS);
    for (String key : List.of("temporalType", "numberType")) {
      if (constraints.hasNonNull(key)) {
        stated.set(key, constraints.get(key));
      }
    }
    // The granularity moved from the presentation to the value constraints. Either place has the same effect.
    for (JsonNode holder : List.of(constraints, artifact.path(UI))) {
      if (holder.hasNonNull("temporalGranularity")) {
        stated.set("temporalGranularity", holder.get("temporalGranularity"));
        break;
      }
    }
    return stated;
  }

  /** One JSON Schema object, with its members in name order and its set-valued keywords as sorted sets. */
  private static ObjectNode schema(ObjectNode schema, boolean constraintsAsWritten) {
    Map<String, JsonNode> members = new TreeMap<>();
    schema.fields().forEachRemaining(member -> {
      String keyword = member.getKey();
      JsonNode value = member.getValue();
      if (keyword.equals(PROPERTIES) && value instanceof ObjectNode properties) {
        members.put(keyword, properties(properties, constraintsAsWritten));
      } else if (SETS.contains(keyword)) {
        ArrayNode set = set(value);
        // An empty list of required properties requires nothing, as an absent one does.
        if (!keyword.equals("required") || !set.isEmpty()) {
          members.put(keyword, set);
        }
      } else {
        members.put(keyword, value(value, constraintsAsWritten));
      }
    });
    ObjectNode sorted = JsonNodeFactory.instance.objectNode();
    members.forEach(sorted::set);
    return sorted;
  }

  /** Property names are data. A property called "title" is not the keyword of that name. */
  private static ObjectNode properties(ObjectNode properties, boolean constraintsAsWritten) {
    ObjectNode shapes = JsonNodeFactory.instance.objectNode();
    properties.fields().forEachRemaining(property ->
        shapes.set(property.getKey(), value(property.getValue(), constraintsAsWritten)));
    return shapes;
  }

  private static JsonNode value(JsonNode value, boolean constraintsAsWritten) {
    if (value instanceof ObjectNode object) {
      return isArtifact(object) ? artifact(object, constraintsAsWritten) : schema(object, constraintsAsWritten);
    }
    if (value instanceof ArrayNode array) {
      ArrayNode shapes = JsonNodeFactory.instance.arrayNode();
      array.forEach(item -> shapes.add(value(item, constraintsAsWritten)));
      return shapes;
    }
    return value;
  }

  private static ArrayNode set(JsonNode value) {
    Map<String, JsonNode> members = new TreeMap<>();
    if (value.isArray()) {
      value.forEach(member -> members.put(member.toString(), member));
    } else {
      members.put(value.toString(), value);
    }
    ArrayNode sorted = JsonNodeFactory.instance.arrayNode();
    members.values().forEach(sorted::add);
    return sorted;
  }

  /** An embedded artifact states its type as a string. In a JSON Schema object, "@type" is not a keyword. */
  private static boolean isArtifact(ObjectNode value) {
    return value.has("@type");
  }
}
