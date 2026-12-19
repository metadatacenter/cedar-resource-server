package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.artifacts.util.ControlledTermVersionFreezer;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Composed coded value constraints as the resource server authorizes them: a revision a write names directly is read
 * under the caller, and every revision a revision already read references is read as the exact published revision it
 * identifies. A published parent the caller can read therefore carries its private dependencies into a bound field,
 * while a direct use of a private revision is refused, in whatever order the resolution reaches it.
 *
 * <p>The same rules govern a standalone definition: each reference it adds must be readable, published, exact and
 * coded, the chain it starts must not return to a revision already in it, and a reference the stored revision
 * already states is retained without the caller's permission. Publication checks every reference again.
 */
class SchemaBindingCompositionTest {

  private static final String PREFIX = "https://repo.metadatacenter.org/value-constraints/";
  private static final String PARENT = PREFIX + "20000000-0000-4000-8000-000000000001";
  private static final String MIDDLE = PREFIX + "20000000-0000-4000-8000-000000000002";
  private static final String LEAF = PREFIX + "20000000-0000-4000-8000-000000000003";
  private static final String DRAFT = PREFIX + "20000000-0000-4000-8000-000000000004";
  private static final String TEXT = PREFIX + "20000000-0000-4000-8000-000000000005";
  private static final String CYCLE_A = PREFIX + "20000000-0000-4000-8000-000000000006";
  private static final String CYCLE_B = PREFIX + "20000000-0000-4000-8000-000000000007";
  private static final String BACK = PREFIX + "20000000-0000-4000-8000-000000000008";
  private static final String SELF = PREFIX + "20000000-0000-4000-8000-000000000009";
  private static final String MISSING = PREFIX + "20000000-0000-4000-8000-000000000010";
  private static final String LEAF_LABEL = "private leaf cell";

  /** The stored revisions, every one of them, whatever the caller may read. */
  private final Map<String, ObjectNode> store = new HashMap<>();
  /** The revisions the caller may read. */
  private final Set<String> readable = new HashSet<>();
  private final List<String> callerReads = new ArrayList<>();
  private final List<String> trustedReads = new ArrayList<>();

  SchemaBindingCompositionTest() {
    put(LEAF, "1.0.0", "published", "values:\n" + classOperand("9000001", LEAF_LABEL));
    put(MIDDLE, "1.0.0", "published", "values:\n" + reference(LEAF, "1.0.0"));
    put(PARENT, "1.0.0", "published",
        "values:\n" + reference(MIDDLE, "1.0.0") + "exclude:\n" + classOperand("9000002", "withdrawn cell"));
    put(DRAFT, "0.0.1", "draft", "values:\n" + classOperand("9000003", "draft cell"));
    put(TEXT, "1.0.0", "published", null);
    put(CYCLE_A, "1.0.0", "published", "values:\n" + reference(CYCLE_B, "1.0.0"));
    put(CYCLE_B, "1.0.0", "published", "values:\n" + reference(CYCLE_A, "1.0.0"));
    put(BACK, "1.0.0", "published", "values:\n" + reference(SELF, "0.0.1"));
    readable.addAll(Set.of(PARENT, DRAFT, TEXT, CYCLE_A, CYCLE_B, BACK));
  }

  // ------------------------------------------------------------------------------------------------- fixtures

  private void put(String id, String version, String status, @Nullable String codedRules) {
    String rules = codedRules == null ? "datatype: xsd:string\nminLength: 2\n" : "datatype: iri\n" + codedRules;
    store.put(id, json(yamlToJson("""
        type: value-constraint
        name: Composition %s
        description: A synthetic definition.
        id: %s
        status: %s
        version: %s
        modelVersion: 1.7.0
        """.formatted(id.substring(id.length() - 2), id, status, version) + rules,
        CedarResourceType.VALUE_CONSTRAINT)));
  }

  private static String classOperand(String code, String label) {
    return """
          - type: class
            sourceAcronym: CL
            termIri: http://purl.obolibrary.org/obo/CL_%s
            termType: class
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

  /** A write whose caller reads only the readable revisions and whose trusted reads answer only exact publications. */
  private SchemaBindingWrite write() {
    return new SchemaBindingWrite(id -> {
      callerReads.add(id);
      return readable.contains(id) && store.containsKey(id) ? store.get(id).deepCopy() : null;
    }, (id, version) -> {
      trustedReads.add(id);
      ObjectNode stored = store.get(id);
      return stored != null && "bibo:published".equals(stored.path("bibo:status").asText())
          && version.equals(stored.path("pav:version").asText()) ? stored.deepCopy() : null;
    });
  }

  private static String boundField(String key, String id) {
    return """
          - key: %s
            type: controlled-term-field
            name: %s
            constraint:
              id: %s
              version: 1.0.0
        """.formatted(key, key, id);
  }

  /** A new definition with these coded rules, as a create body states it. */
  private static ObjectNode definition(@Nullable String id, String values) {
    String identity = id == null ? "" : "id: " + id + "\nstatus: draft\nversion: 0.0.1\nmodelVersion: 1.7.0\n";
    ObjectNode body = json(yamlToJson("""
        type: value-constraint
        name: Composed definition
        description: A definition being written.
        """ + identity + "datatype: iri\nvalues:\n" + values, CedarResourceType.VALUE_CONSTRAINT));
    if (id == null) body.putNull("@id");
    return body;
  }

  private static String yamlToJson(String yaml, CedarResourceType kind) {
    try {
      return ArtifactYamlTranscoder.yamlToJsonString(yaml, kind);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static ObjectNode json(String text) {
    try {
      return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(text);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static JsonNode refused(int status, String reason, Executable action) {
    SchemaBindingWrite.Refusal refusal = assertThrows(SchemaBindingWrite.Refusal.class, action);
    JsonNode body = JsonMapper.MAPPER.valueToTree(refusal.response.getEntity());
    assertEquals(status, refusal.response.getStatus(), body.toString());
    assertEquals(reason, body.path("errorReasonKey").asText(), body.toString());
    return body;
  }

  private void verify(ObjectNode definition, @Nullable JsonNode stored) {
    write().verifyDefinition(definition, CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED,
        SchemaBindingWrite.newReferenceUses(definition, stored));
  }

  // ---------------------------------------------------------------------------------------------- bound fields

  @Test
  void aReadablePublishedParentCarriesItsPrivateDependenciesIntoABoundField() {
    String field = """
        type: controlled-term-field
        name: Cell type
        constraint:
          id: %s
          version: 1.0.0
        """.formatted(PARENT);
    ObjectNode projected = json(write().prepare(CedarResourceType.FIELD, field, true, true, null));

    assertEquals("http://purl.obolibrary.org/obo/CL_9000001",
        projected.at("/_valueConstraints/values/0/resolved/values/0/resolved/values/0/termIri").asText(),
        "the snapshot is self-contained: " + projected.get("_valueConstraints"));
    assertEquals(List.of(PARENT), callerReads, "only the bound revision is read under the caller");
    assertEquals(List.of(MIDDLE, LEAF), trustedReads, "each dependency is read as its exact publication");

    // The JSON the projection produced is accepted as it stands, its snapshot verified the same way.
    callerReads.clear();
    trustedReads.clear();
    String asJson = projected.toString();
    assertEquals(asJson, write().prepare(CedarResourceType.FIELD, asJson, false, true, null));
    assertEquals(List.of(PARENT), callerReads);
    assertEquals(List.of(MIDDLE, LEAF), trustedReads);
  }

  @Test
  void aDirectBindingToAPrivateDependencyIsRefusedInEitherOrder() {
    for (List<String> order : List.of(List.of(PARENT, LEAF), List.of(LEAF, PARENT))) {
      trustedReads.clear();
      String element = "type: element\nname: Cells\nchildren:\n"
          + boundField("First", order.get(0)) + boundField("Second", order.get(1));
      JsonNode body = refused(403, "dependency-unavailable",
          () -> write().prepare(CedarResourceType.ELEMENT, element, true, true, null));
      assertEquals("The referenced value constraint is not available", body.path("message").asText());
      assertFalse(trustedReads.contains(LEAF), "a direct use is never read without the caller's permission");
      assertFalse(body.toString().contains(LEAF_LABEL));
    }
  }

  @Test
  void aBindingWhoseChainReturnsToItselfIsAnInvalidRule() {
    String field = "type: controlled-term-field\nname: Cycle\nconstraint:\n  id: " + CYCLE_A + "\n  version: 1.0.0\n";
    JsonNode body = refused(400, "invalid-rule",
        () -> write().prepare(CedarResourceType.FIELD, field, true, true, null));
    assertEquals("dependency-cycle", body.at("/parameters/failure").asText());
  }

  // ---------------------------------------------------------------------------------------------- definitions

  @Test
  void aNewDefinitionMayReferenceAReadablePublishedChainWithPrivateLinks() {
    assertDoesNotThrow(() -> verify(definition(null, reference(PARENT, "1.0.0")), null));
    assertEquals(List.of(PARENT), callerReads);
    assertEquals(List.of(MIDDLE, LEAF), trustedReads);
  }

  @Test
  void aNewReferenceToARevisionTheCallerCanNotReadIsRefusedWithoutDisclosure() {
    JsonNode hidden = refused(403, "dependency-unavailable", () -> verify(definition(null, reference(LEAF, "1.0.0")),
        null));
    JsonNode missing = refused(403, "dependency-unavailable",
        () -> verify(definition(null, reference(MISSING, "1.0.0")), null));
    assertEquals(missing, hidden, "a private revision and a missing one are refused alike");
    assertEquals("/_valueConstraints/values/0/id", hidden.at("/parameters/path").asText());
    assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED.getValue(), hidden.path("errorKey").asText());
    assertTrue(trustedReads.isEmpty(), "a new reference is never read without the caller's permission");
  }

  @Test
  void aReferenceMustIdentifyAnExactPublishedCodedRevision() {
    refused(400, "not-published", () -> verify(definition(null, reference(DRAFT, "0.0.1")), null));
    refused(400, "version-mismatch", () -> verify(definition(null, reference(PARENT, "2.0.0")), null));
    JsonNode text = refused(400, "incompatible-datatype",
        () -> verify(definition(null, reference(TEXT, "1.0.0")), null));
    assertEquals("/_valueConstraints/values/0", text.at("/parameters/path").asText());
    String intersection = """
          - type: intersection
            of:
              - type: class
                sourceAcronym: CL
                termIri: http://purl.obolibrary.org/obo/CL_0000066
                termType: class
                termLabel: epithelial cell
              - type: reference
                id: %s
                version: 0.0.1
        """.formatted(DRAFT);
    JsonNode nested = refused(400, "not-published", () -> verify(definition(null, intersection), null));
    assertEquals("/_valueConstraints/values/0/of/1/id", nested.at("/parameters/path").asText());
  }

  @Test
  void aChainThatReturnsToARevisionInItIsRefused() {
    JsonNode cycle = refused(400, "invalid-rule", () -> verify(definition(null, reference(CYCLE_A, "1.0.0")), null));
    assertEquals("dependency-cycle", cycle.at("/parameters/failure").asText());

    // A stored revision that refers back to the definition being written.
    JsonNode self = refused(400, "invalid-rule", () -> verify(definition(SELF, reference(BACK, "1.0.0")), null));
    assertEquals("dependency-cycle", self.at("/parameters/failure").asText());
  }

  @Test
  void aChainDeeperThanTheLimitIsRefused() {
    String next = LEAF;
    readable.add(LEAF);
    for (int i = 0; i <= ValueConstraintProjection.Limits.DEFAULT.maxDepth(); i++) {
      String id = PREFIX + "30000000-0000-4000-8000-%012d".formatted(i);
      put(id, "1.0.0", "published", "values:\n" + reference(next, "1.0.0"));
      next = id;
    }
    readable.add(next);
    String top = next;
    refused(400, "dependency-limit", () -> verify(definition(null, reference(top, "1.0.0")), null));
  }

  @Test
  void anUpdateRetainsAReferenceTheStoredRevisionStatesButNotANewOne() {
    ObjectNode stored = definition(SELF, reference(LEAF, "1.0.0"));
    ObjectNode retained = definition(SELF, reference(LEAF, "1.0.0") + reference(PARENT, "1.0.0"));
    assertEquals(Set.of(PARENT), SchemaBindingWrite.newReferenceUses(retained, stored));
    assertDoesNotThrow(() -> verify(retained, stored));
    assertFalse(callerReads.contains(LEAF), "a retained reference is not read under the caller");
    assertTrue(trustedReads.contains(LEAF));

    // The same private reference added by an update is a new use.
    ObjectNode before = definition(SELF, reference(PARENT, "1.0.0"));
    ObjectNode added = definition(SELF, reference(PARENT, "1.0.0") + reference(LEAF, "1.0.0"));
    refused(403, "dependency-unavailable", () -> verify(added, before));

    // So is a retained revision at another version.
    ObjectNode moved = definition(SELF, reference(LEAF, "2.0.0"));
    assertEquals(Set.of(LEAF), SchemaBindingWrite.newReferenceUses(moved, stored));
  }

  @Test
  void aDefinitionWithoutReferencesIsNotRead() {
    assertDoesNotThrow(() -> verify(definition(null, classOperand("9000004", "cell")), null));
    assertTrue(callerReads.isEmpty());
    assertTrue(trustedReads.isEmpty());
  }

  // ------------------------------------------------------------------------------------------------ publication

  @Test
  void publicationPinsEveryOperandAndChecksEveryReferenceAgain() throws Exception {
    ObjectNode draft = definition(SELF, reference(PARENT, "1.0.0"));
    ObjectNode exclusion = (ObjectNode) json("""
        {"type": "ontology", "sourceAcronym": "CL", "sourceSystem": "bioportal", "sourceName": "Cell Ontology"}""");
    ((ObjectNode) draft.get("_valueConstraints")).putArray("exclude").add(exclusion);
    ObjectNode before = draft.deepCopy();
    VersionSpec pin = new VersionSpec("a".repeat(64), Optional.of("2026-07-01"), Optional.of("2026-07-01"));

    ObjectNode candidate = ValueConstraintLifecycle.publicationCandidate(draft, ResourceVersion.forValue("1.0.0"),
        resolver(pin), ValueConstraintLifecycle.PinVerification.unavailable(),
        published -> write().verifyDefinition(published, CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED, Set.of()));
    assertEquals(before, draft, "the stored draft is not modified");
    assertEquals("a".repeat(64), candidate.at("/_valueConstraints/exclude/0/version/id").asText(),
        "an excluded ontology is pinned: " + candidate.get("_valueConstraints"));
    assertEquals(PARENT, candidate.at("/_valueConstraints/values/0/id").asText());
    assertTrue(callerReads.isEmpty(), "publication reads every reference as its exact publication");
    assertEquals(List.of(PARENT, MIDDLE, LEAF), trustedReads);

    ObjectNode cyclic = definition(SELF, reference(CYCLE_A, "1.0.0"));
    refused(400, "invalid-rule", () -> ValueConstraintLifecycle.publicationCandidate(cyclic,
        ResourceVersion.forValue("1.0.0"), resolver(pin), ValueConstraintLifecycle.PinVerification.unavailable(),
        published -> write().verifyDefinition(published, CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED, Set.of())));
    ObjectNode gone = definition(SELF, reference(MISSING, "1.0.0"));
    refused(403, "dependency-unavailable", () -> ValueConstraintLifecycle.publicationCandidate(gone,
        ResourceVersion.forValue("1.0.0"), resolver(pin), ValueConstraintLifecycle.PinVerification.unavailable(),
        published -> write().verifyDefinition(published, CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED, Set.of())));
  }

  private static ControlledTermVersionFreezer.VersionResolver resolver(VersionSpec pin) {
    return new ControlledTermVersionFreezer.VersionResolver() {
      @Override
      public Optional<VersionSpec> currentVersionByAcronym(String acronym) {
        return "CL".equals(acronym) ? Optional.of(pin) : Optional.empty();
      }

      @Override
      public Optional<VersionSpec> currentVersionByClassUri(URI classUri) {
        return Optional.empty();
      }

      @Override
      public Optional<VersionSpec> currentVersionByValueSetCollection(String collection) {
        return Optional.empty();
      }
    };
  }

  // ----------------------------------------------------------------------------------------------- the source

  @Test
  void anExactPublishedReadSkipsTheCapabilityButOnlyForAMintedIdentityAndVersion() throws Exception {
    List<String> asked = new ArrayList<>();
    ValueConstraintCommandSource source = new ValueConstraintCommandSource(PREFIX,
        vid -> { asked.add("access " + vid.getId()); return false; },
        vid -> { asked.add("fetch " + vid.getId()); return new ValueConstraintCommandSource.Answer(404, null); },
        (vid, version) -> {
          asked.add("exact " + vid.getId() + " " + version);
          return new ValueConstraintCommandSource.Answer(200, store.get(vid.getId()).toString().getBytes());
        });

    assertEquals(LEAF, source.read(LEAF, "1.0.0").path("@id").asText());
    assertEquals(List.of("exact " + LEAF + " 1.0.0"), asked, "the capability is not consulted");
    asked.clear();
    assertEquals(null, source.read(LEAF), "the caller's own read still needs the capability");
    assertEquals(List.of("access " + LEAF), asked);
    asked.clear();
    for (String[] refused : new String[][]{{"https://elsewhere.org/x", "1.0.0"}, {LEAF, "1.0"}, {LEAF, "1.0.0&x=y"}}) {
      assertEquals(null, source.read(refused[0], refused[1]));
    }
    assertTrue(asked.isEmpty(), "nothing outside a minted identity and an exact version is fetched");
    ValueConstraintCommandSource withoutExact = new ValueConstraintCommandSource(PREFIX, vid -> true,
        vid -> new ValueConstraintCommandSource.Answer(404, null));
    assertEquals(null, withoutExact.read(LEAF, "1.0.0"));
  }
}
