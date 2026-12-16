package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which schemas carry a binding, and how a write over a stored schema fails. A binding nested in items or
 * properties counts. An update over a stored binding that can not be read is refused rather than checked as
 * if nothing were stored, and a YAML failure is never reported as a JSON one.
 */
class SchemaBindingWriteTest {

  private static final String ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String JSON_FAILURE = "The field binding or schema could not be read";

  private static final String DEFINITION = """
      type: value-constraint
      name: Specimen identifier
      description: Study specimen codes begin with SP- and contain 3 to 13 uppercase letters or digits after the prefix.
      id: %s
      status: published
      version: 1.2.2
      modelVersion: 1.7.0
      datatype: xsd:string
      minLength: 6
      maxLength: 16
      regex: ^SP-[A-Z0-9]+$
      """.formatted(ID);

  private static final String BOUND_FIELD = """
      type: text-field
      name: Specimen ID at collection
      description: Enter the identifier on the collection tube.
      constraint:
        id: %s
        version: 1.2.2
      """.formatted(ID);

  // Bound schemas

  @Test
  void onlyAnObjectCarryingAReferenceSomewhereIsBound() {
    assertFalse(SchemaBindingWrite.bound(null));
    assertFalse(SchemaBindingWrite.bound(TextNode.valueOf("_valueConstraintRef")));
    assertFalse(SchemaBindingWrite.bound(json("{}")));
    assertFalse(SchemaBindingWrite.bound(json("{\"items\": {}, \"properties\": {\"a\": {}}}")));
    assertTrue(SchemaBindingWrite.bound(json("{\"_valueConstraintRef\": {}}")));
  }

  @Test
  void aReferenceNestedInItemsOrPropertiesIsBound() {
    assertTrue(SchemaBindingWrite.bound(json("{\"items\": {\"_valueConstraintRef\": {}}}")));
    assertTrue(SchemaBindingWrite.bound(json("{\"properties\": {\"a\": {}, \"b\": {\"_valueConstraintRef\": {}}}}")));
    assertTrue(SchemaBindingWrite.bound(json(
        "{\"properties\": {\"list\": {\"items\": {\"properties\": {\"x\": {\"_valueConstraintRef\": {}}}}}}}")));
  }

  // Updates over a stored schema

  @Test
  void anUnchangedBindingIsAcceptedOverItsStoredSchema() throws Exception {
    SchemaBindingWrite write = write();
    String field = write.prepare(CedarResourceType.FIELD, BOUND_FIELD, true, true, null);
    assertEquals(field, write.prepare(CedarResourceType.FIELD, field, false, true, json(field)));
  }

  @Test
  void anUpdateOverAnUnreadableStoredBindingIsRefused() throws Exception {
    SchemaBindingWrite write = write();
    String field = write.prepare(CedarResourceType.FIELD, BOUND_FIELD, true, true, null);
    // The same request is accepted as a create, so only the stored schema can cause the refusal.
    assertEquals(field, write.prepare(CedarResourceType.FIELD, field, false, true, null));
    ObjectNode unreadable = json("{\"_valueConstraintRef\": {\"id\": \"" + ID + "\", \"version\": \"1.2.2\"}}");
    refused(400, () -> write.prepare(CedarResourceType.FIELD, field, false, true, unreadable));
  }

  // Unreadable bodies

  @Test
  void anUnreadableJsonBodyIsReportedAsJson() {
    SchemaBindingWrite.Refusal refusal = refused(400,
        () -> write().prepare(CedarResourceType.FIELD, "{", false, true, null));
    assertEquals(JSON_FAILURE, message(refusal));
  }

  @Test
  void anUnreadableYamlBodyIsNeverReportedAsJson() {
    for (boolean enabled : new boolean[]{true, false}) {
      SchemaBindingWrite.Refusal refusal = refused(400, () -> write().prepare(CedarResourceType.FIELD,
          "type: text-field\nname: [unclosed\n", true, enabled, null));
      assertNotEquals(JSON_FAILURE, message(refusal));
    }
  }

  // Fixtures

  /** A write whose source holds one published revision. */
  private static SchemaBindingWrite write() {
    ObjectNode definition;
    try {
      definition = json(ArtifactYamlTranscoder.yamlToJsonString(DEFINITION, CedarResourceType.VALUE_CONSTRAINT));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
    return new SchemaBindingWrite(id -> ID.equals(id) ? definition.deepCopy() : null);
  }

  private static SchemaBindingWrite.Refusal refused(int status, Executable action) {
    SchemaBindingWrite.Refusal refusal = assertThrows(SchemaBindingWrite.Refusal.class, action);
    assertEquals(status, refusal.response.getStatus(), body(refusal).toString());
    return refusal;
  }

  private static String message(SchemaBindingWrite.Refusal refusal) {
    return body(refusal).path("message").asText();
  }

  private static JsonNode body(SchemaBindingWrite.Refusal refusal) {
    return JsonMapper.MAPPER.valueToTree(refusal.response.getEntity());
  }

  private static ObjectNode json(String text) {
    try {
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(text);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }
}
