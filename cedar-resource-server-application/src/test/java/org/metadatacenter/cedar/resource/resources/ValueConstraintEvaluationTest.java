package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The rules a saved coded value constraint sends the terminology server, and the parameters and term selectors the
 * evaluation routes accept, without a server.
 *
 * <p>Every reference is read as the exact published revision it identifies and carried, resolved, in the form a bound
 * field's snapshot takes. Nothing about a dependency except its rules is sent.
 */
class ValueConstraintEvaluationTest {

  private static final String PREFIX = "https://repo.metadatacenter.org/value-constraints/";
  private static final String SUBJECT = PREFIX + "30000000-0000-4000-8000-000000000001";
  private static final String PARENT = PREFIX + "30000000-0000-4000-8000-000000000002";
  private static final String LEAF = PREFIX + "30000000-0000-4000-8000-000000000003";
  private static final String EXCLUDED = PREFIX + "30000000-0000-4000-8000-000000000004";
  private static final String DRAFT = PREFIX + "30000000-0000-4000-8000-000000000005";
  private static final String CYCLE_A = PREFIX + "30000000-0000-4000-8000-000000000006";
  private static final String CYCLE_B = PREFIX + "30000000-0000-4000-8000-000000000007";
  private static final String MISSING = PREFIX + "30000000-0000-4000-8000-000000000008";
  private static final String WIDE = PREFIX + "30000000-0000-4000-8000-000000000009";

  private final Map<String, ObjectNode> store = new HashMap<>();
  /** Every exact read, as "identifier@version". */
  private final List<String> exactReads = new ArrayList<>();

  ValueConstraintEvaluationTest() {
    put(LEAF, "1.0.0", "published", "values:\n" + classOperand("9100001", "private leaf cell"));
    put(PARENT, "1.0.0", "published", "includeInactive: true\nvalues:\n" + reference(LEAF, "1.0.0")
        + classOperand("9100002", "parent cell"));
    put(EXCLUDED, "1.0.0", "published", "values:\n" + classOperand("9100003", "withdrawn cell"));
    put(DRAFT, "0.0.1", "draft", "values:\n" + classOperand("9100004", "draft cell"));
    put(CYCLE_A, "1.0.0", "published", "values:\n" + reference(CYCLE_B, "1.0.0"));
    put(CYCLE_B, "1.0.0", "published", "values:\n" + reference(CYCLE_A, "1.0.0"));
  }

  // Rules

  @Test
  void aFlatDefinitionIsSentAsItsValuesWithoutTheDatatype() {
    ObjectNode stored = definition(SUBJECT, "0.0.1", "draft",
        "values:\n" + classOperand("9100010", "flat cell") + classOperand("9100011", "other cell"));

    ObjectNode rules = ValueConstraintEvaluation.terminologyRules(stored, dependencies());

    assertEquals(Set.of("values"), fieldNames(rules), rules.toString());
    assertEquals(stored.at("/_valueConstraints/values"), rules.path("values"));
    assertEquals(List.of(), exactReads, "a flat definition reads nothing");
  }

  @Test
  void includeInactiveIsSentOnlyWhenTrue() {
    ObjectNode stored = definition(SUBJECT, "0.0.1", "draft",
        "includeInactive: true\nvalues:\n" + classOperand("9100012", "inactive cell"));

    ObjectNode rules = ValueConstraintEvaluation.terminologyRules(stored, dependencies());

    assertTrue(rules.path("includeInactive").asBoolean(), rules.toString());
  }

  @Test
  void everyReferenceCarriesItsExactPublishedRulesAtEveryDepth() {
    ObjectNode stored = definition(SUBJECT, "0.0.1", "draft", "values:\n"
        + "  - type: intersection\n    of:\n" + indent(classOperand("9100013", "intersected cell"))
        + indent(reference(PARENT, "1.0.0"))
        + "exclude:\n" + reference(EXCLUDED, "1.0.0"));

    ObjectNode rules = ValueConstraintEvaluation.terminologyRules(stored, dependencies());

    JsonNode parent = rules.at("/values/0/of/1");
    assertEquals("reference", parent.path("type").asText(), rules.toString());
    assertEquals(PARENT, parent.path("id").asText());
    assertEquals("1.0.0", parent.path("version").asText());
    assertEquals(List.of("includeInactive", "values"), names(parent.path("resolved")),
        "resolved rules state includeInactive first and leave out an empty exclude");
    assertTrue(parent.at("/resolved/includeInactive").asBoolean());
    JsonNode leaf = parent.at("/resolved/values/0");
    assertEquals(LEAF, leaf.path("id").asText());
    assertFalse(leaf.at("/resolved/includeInactive").asBoolean(true), "the leaf's own flag is stated");
    assertEquals("http://purl.obolibrary.org/obo/CL_9100001", leaf.at("/resolved/values/0/termIri").asText());
    assertEquals("http://purl.obolibrary.org/obo/CL_9100002", parent.at("/resolved/values/1/termIri").asText());
    assertEquals("http://purl.obolibrary.org/obo/CL_9100003", rules.at("/exclude/0/resolved/values/0/termIri").asText());
    assertFalse(rules.has("includeInactive"), "false is the default and is left out");

    assertEquals(Set.of(PARENT + "@1.0.0", LEAF + "@1.0.0", EXCLUDED + "@1.0.0"), Set.copyOf(exactReads),
        "every dependency, direct or transitive, is read as its exact publication");
    for (String metadata : List.of("Evaluation fixture", "A synthetic definition.", "bibo:", "pav:", "schema:")) {
      assertFalse(rules.toString().contains(metadata), "a dependency's metadata was sent: " + metadata);
    }
  }

  @Test
  void aSharedDependencyIsReadOnceAndCarriedWhereverItIsReferenced() {
    ObjectNode stored = definition(SUBJECT, "0.0.1", "draft",
        "values:\n" + reference(PARENT, "1.0.0") + reference(LEAF, "1.0.0"));

    ObjectNode rules = ValueConstraintEvaluation.terminologyRules(stored, dependencies());

    assertEquals(rules.at("/values/1/resolved"), rules.at("/values/0/resolved/values/0/resolved"));
    assertEquals(1, exactReads.stream().filter(read -> read.startsWith(LEAF)).count(), exactReads.toString());
  }

  @Test
  void aDefinitionThatIsNotCodedIsRefused() {
    ObjectNode stored = definition(SUBJECT, "0.0.1", "draft", null);

    Response refused = refusal(() -> ValueConstraintEvaluation.terminologyRules(stored, dependencies()));

    assertEquals(400, refused.getStatus());
    assertEquals("incompatible-datatype", entity(refused).path("errorReasonKey").asText());
    assertEquals("xsd:string", entity(refused).at("/parameters/datatype").asText());
  }

  @Test
  void aReferenceThatDoesNotResolveIsRefusedWithoutNamingIt() {
    Response draft = refusal(() -> ValueConstraintEvaluation.terminologyRules(
        definition(SUBJECT, "0.0.1", "draft", "values:\n" + reference(DRAFT, "0.0.1")), dependencies()));
    Response missing = refusal(() -> ValueConstraintEvaluation.terminologyRules(
        definition(SUBJECT, "0.0.1", "draft", "values:\n" + reference(MISSING, "1.0.0")), dependencies()));
    Response cycle = refusal(() -> ValueConstraintEvaluation.terminologyRules(
        definition(SUBJECT, "0.0.1", "draft", "values:\n" + reference(CYCLE_A, "1.0.0")), dependencies()));

    // The artifact server answers an exact read of a draft as it answers one of a missing revision.
    for (Response hidden : List.of(draft, missing)) {
      assertEquals(403, hidden.getStatus(), entity(hidden).toString());
      assertEquals("dependency-unavailable", entity(hidden).path("errorReasonKey").asText());
    }
    assertEquals(entity(missing).path("message"), entity(draft).path("message"));
    assertFalse(entity(draft).toString().contains(DRAFT), "the refusal names the hidden revision");
    assertEquals(400, cycle.getStatus());
    assertEquals("dependency-cycle", entity(cycle).at("/parameters/failure").asText());
  }

  @Test
  void anUnreachableDependencyIsUnavailable() {
    ObjectNode stored = definition(SUBJECT, "0.0.1", "draft", "values:\n" + reference(PARENT, "1.0.0"));
    SchemaBindingWrite outage = ValueConstraintEvaluation.dependencies(PREFIX,
        (id, version) -> new ValueConstraintCommandSource.Answer(502, null));

    assertEquals(503, refusal(() -> ValueConstraintEvaluation.terminologyRules(stored, outage)).getStatus());
  }

  @Test
  void aResolvedRuleThatHoldsTooManyOperandsIsRefused() {
    StringBuilder values = new StringBuilder("values:\n");
    for (int i = 0; i < 101; i++) values.append(classOperand(String.format("92%05d", i), "wide cell " + i));
    put(WIDE, "1.0.0", "published", values.toString());
    StringBuilder references = new StringBuilder("values:\n");
    for (int i = 0; i < 100; i++) references.append("  - type: intersection\n    of:\n")
        .append(indent(reference(WIDE, "1.0.0"))).append(indent(classOperand(String.format("91%05d", i), "anchor " + i)));

    Response refused = refusal(() -> ValueConstraintEvaluation.terminologyRules(
        definition(SUBJECT, "0.0.1", "draft", references.toString()), dependencies()));

    assertEquals(400, refused.getStatus());
    assertEquals("dependency-limit", entity(refused).path("errorReasonKey").asText());
  }

  @Test
  void aStoredAnswerIsReadOnlyWhenItIsADefinition() throws Exception {
    byte[] body = JsonMapper.STRICT_MAPPER.writeValueAsBytes(store.get(LEAF));
    assertEquals(LEAF, ValueConstraintEvaluation.storedDefinition(
        new ValueConstraintCommandSource.Answer(200, body), LEAF).path("@id").asText());
    assertThrows(org.metadatacenter.exception.CedarObjectNotFoundException.class,
        () -> ValueConstraintEvaluation.storedDefinition(new ValueConstraintCommandSource.Answer(404, null), LEAF));
    for (var unreadable : List.of(new ValueConstraintCommandSource.Answer(500, body),
        new ValueConstraintCommandSource.Answer(200, "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        new ValueConstraintCommandSource.Answer(200, "{".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
        new ValueConstraintCommandSource.Answer(200, new byte[ValueConstraintCommandSource.MAX_BYTES + 1]))) {
      assertEquals(503, refusal(() -> ValueConstraintEvaluation.storedDefinition(unreadable, LEAF)).getStatus());
    }
  }

  // Expansion parameters

  @Test
  void aPageOutsideTheTerminologyServersBoundsIsRefused() {
    assertNull(query(null, null, null).refusal());
    assertNull(query(1, null, 0).refusal());
    assertNull(query(null, 200, null).refusal());
    assertNull(query(25, 25, 10).refusal());
    for (var refused : List.of(query(0, null, null), query(201, null, null), query(null, 0, null),
        query(null, 201, null), query(10, 20, null), query(null, null, -1))) {
      Response answer = refused.refusal();
      assertNotNull(answer, refused.toString());
      assertEquals(400, answer.getStatus());
      assertEquals("invalidInput", entity(answer).path("errorKey").asText());
    }
  }

  @Test
  void anExpansionRequestCarriesOnlyTheParametersSent() {
    ObjectNode rules = JsonMapper.STRICT_MAPPER.createObjectNode();
    rules.putArray("values");

    ObjectNode bare = query(null, null, null).request(rules);
    assertEquals(Set.of("valueConstraints"), fieldNames(bare));

    ObjectNode full = new ValueConstraintEvaluation.ExpansionQuery("cell", 20, 20, 40, true, "fr").request(rules);
    assertEquals(rules, full.path("valueConstraints"));
    assertEquals("cell", full.path("filter").asText());
    assertEquals(20, full.path("limit").asInt());
    assertEquals(20, full.path("count").asInt());
    assertEquals(40, full.path("offset").asInt());
    assertTrue(full.path("activeOnly").asBoolean());
    assertEquals("fr", full.path("lang").asText());

    assertFalse(new ValueConstraintEvaluation.ExpansionQuery(null, null, null, null, null, " ").request(rules)
        .has("lang"), "a blank language is not sent");
  }

  @Test
  void aDiffComparesAgainstAsBeforeWithTheSubjectAsAfter() {
    ObjectNode before = JsonMapper.STRICT_MAPPER.createObjectNode().put("side", "against");
    ObjectNode after = JsonMapper.STRICT_MAPPER.createObjectNode().put("side", "subject");

    ObjectNode request = ValueConstraintEvaluation.diffRequest(before, after, "de");

    assertEquals("against", request.at("/before/side").asText());
    assertEquals("subject", request.at("/after/side").asText());
    assertEquals("de", request.path("lang").asText());
    assertFalse(ValueConstraintEvaluation.diffRequest(before, after, null).has("lang"));
  }

  // Term selectors

  @Test
  void aTermIsIdentifiedByItsIriOrBySystemAndCode() {
    assertEquals(Set.of("termIri"),
        fieldNames(ValueConstraintEvaluation.termSelector("{\"termIri\": \"http://purl.obolibrary.org/obo/CL_1\"}")));
    assertEquals(Set.of("system", "code"),
        fieldNames(ValueConstraintEvaluation.termSelector("{\"system\": \"CL\", \"code\": \"CL:1\"}")));
    assertEquals(Set.of("system", "code", "version"), fieldNames(ValueConstraintEvaluation.termSelector(
        "{\"system\": \"CL\", \"code\": \"CL:1\", \"version\": \"2026-01-01\"}")));
    // A code mapping an earlier answer reported is relayed for the terminology server to check.
    assertEquals(Set.of("system", "code", "codeMapping"), fieldNames(ValueConstraintEvaluation.termSelector(
        "{\"system\": \"CL\", \"code\": \"CL:1\", \"codeMapping\": \"" + "a".repeat(64) + "\"}")));
    assertEquals(Set.of("system", "code", "codeMapping"), fieldNames(ValueConstraintEvaluation.termSelector(
        "{\"system\": \"CL\", \"code\": \"CL:1\", \"codeMapping\": {\"id\": \"x\"}}")));

    ObjectNode rules = JsonMapper.STRICT_MAPPER.createObjectNode();
    rules.putArray("values");
    ObjectNode request = ValueConstraintEvaluation.verificationRequest(
        ValueConstraintEvaluation.termSelector("{\"system\": \"CL\", \"code\": \"CL:1\"}"), rules);
    assertEquals(Set.of("system", "code", "valueConstraints"), fieldNames(request));
  }

  @Test
  void anyOtherBodyIsRefused() {
    for (String body : List.of("", "[]", "\"x\"", "{}", "{\"termIri\": \"http://x.org/1\", \"system\": \"CL\"}",
        "{\"termIri\": \"http://x.org/1\", \"version\": \"1\"}", "{\"system\": \"CL\"}", "{\"code\": \"CL:1\"}",
        "{\"termIri\": \"\"}", "{\"termIri\": 3}", "{\"system\": \"CL\", \"code\": \" \"}",
        "{\"system\": \"CL\", \"code\": \"CL:1\", \"version\": 2}", "{\"termIri\": \"http://x.org/1\", \"lang\": \"fr\"}",
        "{\"termIri\": \"http://x.org/1\", \"valueConstraints\": {}}",
        "{\"termIri\": \"http://x.org/1\", \"codeMapping\": \"x\"}",
        "{\"system\": \"CL\", \"code\": \"CL:1\", \"codeMapping\": 3}",
        "{\"system\": \"CL\", \"code\": \"CL:1\", \"codeMapping\": [\"x\"]}")) {
      Response refused = refusal(() -> ValueConstraintEvaluation.termSelector(body));
      assertEquals(400, refused.getStatus(), body);
      assertEquals("invalidInput", entity(refused).path("errorKey").asText(), body);
    }
    Response malformed = refusal(() -> ValueConstraintEvaluation.termSelector("{\"termIri\":"));
    assertEquals(400, malformed.getStatus());
    assertEquals("malformedJsonRequestBody", entity(malformed).path("errorKey").asText());
  }

  // Fixtures

  private SchemaBindingWrite dependencies() {
    return ValueConstraintEvaluation.dependencies(PREFIX, (id, version) -> {
      exactReads.add(id.getId() + "@" + version);
      ObjectNode stored = store.get(id.getId());
      if (stored == null || !"bibo:published".equals(stored.path("bibo:status").asText())
          || !version.equals(stored.path("pav:version").asText())) {
        return new ValueConstraintCommandSource.Answer(404, null);
      }
      return new ValueConstraintCommandSource.Answer(200, JsonMapper.STRICT_MAPPER.writeValueAsBytes(stored));
    });
  }

  private static ValueConstraintEvaluation.ExpansionQuery query(@Nullable Integer limit, @Nullable Integer count,
                                                                @Nullable Integer offset) {
    return new ValueConstraintEvaluation.ExpansionQuery(null, limit, count, offset, null, null);
  }

  private void put(String id, String version, String status, String codedRules) {
    store.put(id, definition(id, version, status, codedRules));
  }

  private static ObjectNode definition(String id, String version, String status, @Nullable String codedRules) {
    String rules = codedRules == null ? "datatype: xsd:string\nminLength: 2\n" : "datatype: iri\n" + codedRules;
    String yaml = """
        type: value-constraint
        name: Evaluation fixture
        description: A synthetic definition.
        id: %s
        status: %s
        version: %s
        modelVersion: 1.7.0
        """.formatted(id, status, version) + rules;
    try {
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
          ArtifactYamlTranscoder.yamlToJsonString(yaml, CedarResourceType.VALUE_CONSTRAINT));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static String classOperand(String code, String label) {
    return """
          - type: term
            vocabulary:
              acronym: CL
              system: bioportal
            termIri: http://purl.obolibrary.org/obo/CL_%s
            termLabel: %s
        """.formatted(code, label);
  }

  private static String reference(String id, String version) {
    return """
          - type: reference
            id: %s
            version: %s
        """.formatted(id, version);
  }

  /** An operand list item nested one level deeper, as an intersection's {@code of} holds it. */
  private static String indent(String operand) {
    return operand.lines().map(line -> "    " + line).reduce("", (all, line) -> all + line + "\n");
  }

  private static Response refusal(org.junit.jupiter.api.function.Executable action) {
    return assertThrows(SchemaBindingWrite.Refusal.class, action).response;
  }

  private static JsonNode entity(Response response) {
    return JsonMapper.STRICT_MAPPER.valueToTree(response.getEntity());
  }

  private static Set<String> fieldNames(JsonNode node) {
    return Set.copyOf(names(node));
  }

  private static List<String> names(JsonNode node) {
    List<String> names = new ArrayList<>();
    node.fieldNames().forEachRemaining(names::add);
    return names;
  }
}
