package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.model.CedarResourceType;
import org.mockito.Mockito;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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
  private static final String SECOND = ID.substring(0, ID.length() - 1) + "2";
  private static final CedarResourceType TEMPLATE = CedarResourceType.TEMPLATE;

  private static String nested(String extra) {
    return """
        type: template
        name: Specimen intake
        children:
          - key: specimen
            type: element
            name: Specimen
            configuration:
              multiple: true
              minItems: 0
              maxItems: 4
            children:
              - key: first
                type: text-field
                name: First identifier
                id: https://repo.metadatacenter.org/template-fields/20000000-0000-4000-8000-000000000001
                constraint: {id: "%s", version: 1.2.2}
        """.formatted(ID) + extra;
  }

  private static String anotherUse(String id) {
    return """
              - key: receipt
                type: text-field
                name: Receipt identifier
                id: https://repo.metadatacenter.org/template-fields/20000000-0000-4000-8000-000000000002
                constraint: {id: "%s", version: 1.2.2}
        """.formatted(id);
  }

  private static ObjectNode definition(String id) throws IOException {
    return json(ArtifactYamlTranscoder.yamlToJsonString(DEFINITION.replace(ID, id), CedarResourceType.VALUE_CONSTRAINT));
  }

  @Test
  void newAccessIsDecidedPerOccurrenceBeforeCollectingTheIds() {
    var reader = JsonArtifactReader.forAuthoring();
    var prior = reader.readTemplateSchemaArtifact(json(write().prepare(TEMPLATE, nested(""), true, true, null)));
    assertEquals(Set.of(), SchemaBindingWrite.newBindingUses(prior, prior));
    for (String added : List.of(ID, SECOND)) {
      var both = new SchemaBindingWrite(SchemaBindingWriteTest::definition);
      String submitted = both.prepare(TEMPLATE, nested(anotherUse(added)), true, true, null);
      var request = reader.readTemplateSchemaArtifact(json(submitted));
      assertEquals(Set.of(added), SchemaBindingWrite.newBindingUses(request, prior));
      assertEquals(added.equals(ID) ? Set.of(ID) : Set.of(ID, SECOND), SchemaBindingWrite.newBindingUses(request, null));
    }
  }

  @Test
  void anUnrecognizedBindingPathRequiresAccessToEverySource() {
    var reader = JsonArtifactReader.forAuthoring();
    var prior = reader.readTemplateSchemaArtifact(json(write().prepare(TEMPLATE, nested(""), true, true, null)));
    var writer = new SchemaBindingWrite(SchemaBindingWriteTest::definition);
    var request = reader.readTemplateSchemaArtifact(json(writer.prepare(TEMPLATE,
        nested(anotherUse(SECOND)), true, true, null)));

    // Simulate the projection library reporting a new occurrence path before this server knows it.
    try (var projection = Mockito.mockStatic(ValueConstraintProjection.class, Mockito.CALLS_REAL_METHODS)) {
      projection.when(() -> ValueConstraintProjection.requireRetainedBindings(prior, request))
          .thenReturn(List.of("/unknown/receipt/"));
      assertEquals(Set.of(ID, SECOND), SchemaBindingWrite.newBindingUses(request, prior));
    }
  }

  @Test
  void detachingTheLastYamlBindingNeedsPermissionEvenWithoutAnotherLookup() {
    var field = CedarResourceType.FIELD;
    var prior = json(write().prepare(field, BOUND_FIELD, true, true, null));
    String plain = "type: text-field\nname: Plain field\n";
    var refusal = refused(403, () -> write().prepare(field, plain, true, false, prior, true));
    assertEquals("bindingWritesDisabled", body(refusal).path("errorReasonKey").asText());
    String detached = write().prepare(field, plain, true, true, prior, true);
    assertFalse(json(detached).has("_valueConstraintRef"));
    assertEquals(detached, write().prepare(field, detached, false, false, json(detached), true));
  }

  @Test
  void aRetainedNestedUseDoesNotAuthorizeAnotherOccurrenceAfterRevocation() {
    String update = nested(anotherUse(ID));
    String priorJson = write().prepare(TEMPLATE, nested(""), true, true, null);
    String both = write().prepare(TEMPLATE, update, true, true, null);
    for (boolean yaml : List.of(false, true)) {
      var reads = new ArrayList<String>();
      var stored = json(priorJson);
      new SchemaBindingWrite(id -> { reads.add(id); return null; })
          .prepare(TEMPLATE, yaml ? nested("") : priorJson, yaml, true, stored);
      assertTrue(reads.isEmpty());
      var denied = new SchemaBindingWrite(id -> { reads.add(id); return null; });
      var refusal = refused(403, () -> denied.prepare(TEMPLATE, yaml ? update : both, yaml, true, stored));
      assertEquals(List.of(ID), reads);
      assertEquals("dependency-unavailable", body(refusal).path("errorReasonKey").asText());
      assertEquals("The referenced value constraint is not available", message(refusal));
      assertEquals(json(priorJson), stored);
    }
  }

  @Test
  void explicitDetachRechecksTheRemainingBindingInEitherFormat() {
    String both = nested(anotherUse(SECOND));
    String one = both.replace("constraint: {id: \"" + ID + "\", version: 1.2.2}", "minLength: 6");
    var stored = json(new SchemaBindingWrite(SchemaBindingWriteTest::definition).prepare(TEMPLATE, both, true, true, null));
    String oneJson = new SchemaBindingWrite(SchemaBindingWriteTest::definition).prepare(TEMPLATE, one, true, true, null);
    for (boolean yaml : List.of(false, true)) {
      String input = yaml ? one : oneJson;
      var reads = new ArrayList<String>();
      var revoked = new SchemaBindingWrite(id -> { reads.add(id); return null; });
      refused(403, () -> revoked.prepare(TEMPLATE, input, yaml, true, stored, true));
      assertEquals(List.of(SECOND), reads);
      var disabled = refused(403, () -> write().prepare(TEMPLATE, input, yaml, false, stored, true));
      assertEquals("bindingWritesDisabled", body(disabled).path("errorReasonKey").asText());
      var allowed = new SchemaBindingWrite(id -> SECOND.equals(id) ? definition(id) : null);
      var result = json(allowed.prepare(TEMPLATE, input, yaml, true, stored, true)).at("/properties/specimen/items/properties");
      assertFalse(result.path("first").has("_valueConstraintRef"));
      assertEquals(6, result.at("/first/_valueConstraints/minLength").asInt());
      assertEquals(SECOND, result.at("/receipt/_valueConstraintRef/id").asText());
    }
  }

  @Test
  void detachingTheLastBindingPreservesTheJsonAndRequiresEnabledWrites() {
    var stored = json(write().prepare(CedarResourceType.FIELD, BOUND_FIELD, true, true, null));
    var plain = stored.deepCopy();
    plain.remove("_valueConstraintRef");
    String input = plain.toPrettyString();
    assertEquals(input, write().prepare(CedarResourceType.FIELD, input, false, true, stored, true));
    refused(403, () -> write().prepare(CedarResourceType.FIELD, input, false, false, stored, true));
    assertEquals(input, write().prepare(CedarResourceType.FIELD, input, false, false, null, true));
  }

  @Test
  void disablingBindingWritesStillAllowsOrdinaryUnboundEdits() {
    String yaml = "type: text-field\nname: Plain field\n";
    String plain = write().prepare(CedarResourceType.FIELD, yaml, true, false, null);
    var stored = json(plain);
    assertEquals(plain, write().prepare(CedarResourceType.FIELD, plain, false, false, stored));
    assertEquals(stored, json(write().prepare(CedarResourceType.FIELD, yaml, true, false, stored, true)));
    var bound = json(write().prepare(CedarResourceType.FIELD, BOUND_FIELD, true, true, null));
    assertEquals(plain, write().prepare(CedarResourceType.FIELD, plain, false, false, bound, false));
    assertEquals("[]", write().prepare(CedarResourceType.FIELD, "[]", false, false, bound, true));
  }

  private static SchemaBindingWrite write() {
    ObjectNode definition;
    try {
      definition = definition(ID);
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
