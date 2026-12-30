package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The helpers behind the non-persisting value-constraint commands, without a server.
 *
 * <p>The source is checked for what it refuses to touch as well as for what it returns: a foreign identity or an
 * unreadable revision must never reach the artifact server. The binding cases run the write path's own
 * {@link SchemaBindingWrite} over the source, so a command accepts exactly the bindings a new use would.
 */
public class ValueConstraintCommandTest {

  private static final String COLLECTION = "https://repo.metadatacenter.org/value-constraints/";
  private static final String TEXT_ID = COLLECTION + "10000000-0000-4000-8000-000000000001";
  private static final String NUMERIC_ID = COLLECTION + "10000000-0000-4000-8000-000000000002";
  private static final String DRAFT_ID = COLLECTION + "10000000-0000-4000-8000-000000000009";

  private static final String TEXT_DEFINITION = """
      type: value-constraint
      name: Specimen identifier
      description: Study specimen codes begin with SP- and contain 3 to 13 uppercase letters or digits after the prefix.
      id: %s
      status: %s
      version: %s
      modelVersion: 1.7.0
      datatype: xsd:string
      minLength: 6
      maxLength: 16
      regex: ^SP-[A-Z0-9]+$
      """;

  private static final String NUMERIC_DEFINITION = """
      type: value-constraint
      name: Percentage to one decimal place
      description: Percentage from zero through one hundred.
      id: %s
      status: published
      version: 1.3.3
      modelVersion: 1.7.0
      datatype: xsd:decimal
      unit: "%%"
      minValue: 0
      maxValue: 100
      decimalPlaces: 1
      """;

  private static final String MINIMAL_DEFINITION = """
      type: value-constraint
      name: Specimen identifier
      description: Study specimen codes begin with SP-.
      datatype: xsd:string
      minLength: 6
      maxLength: 16
      regex: '^SP-[A-Z0-9]+$'
      """;

  private static final String BOUND_FIELD = """
      type: text-field
      name: Specimen ID at collection
      description: Enter the identifier on the collection tube.
      constraint:
        id: %s
        version: %s
      """;

  // The source

  @Test
  public void aForeignOrMalformedIdentityIsAbsentWithoutAnyCheckOrRead() throws Exception {
    List<String> touched = new ArrayList<>();
    ValueConstraintCommandSource source = new ValueConstraintCommandSource(COLLECTION,
        id -> { touched.add("access " + id.getId()); return true; },
        id -> { touched.add("fetch " + id.getId()); return new ValueConstraintCommandSource.Answer(200, bytes("{}")); });

    for (String id : List.of(
        "https://elsewhere.example/value-constraints/10000000-0000-4000-8000-000000000001",
        "https://repo.metadatacenter.org/template-fields/10000000-0000-4000-8000-000000000001",
        COLLECTION + "not-a-uuid",
        COLLECTION + "10000000-0000-4000-8000-000000000001/../../templates",
        COLLECTION + "10000000-0000-4000-8000-000000000001?x=1",
        "")) {
      Assertions.assertNull(source.read(id), id);
    }
    Assertions.assertEquals(List.of(), touched, "a foreign identity must not be checked or fetched");
  }

  @Test
  public void anUnreadableRevisionIsAbsentAndNeverFetched() throws Exception {
    List<String> fetched = new ArrayList<>();
    ValueConstraintCommandSource source = new ValueConstraintCommandSource(COLLECTION, id -> false,
        id -> { fetched.add(id.getId()); return new ValueConstraintCommandSource.Answer(200, bytes("{}")); });

    Assertions.assertNull(source.read(TEXT_ID));
    Assertions.assertEquals(List.of(), fetched, "the caller's access is confirmed before the artifact server is asked");
  }

  @Test
  public void aMissingOrHiddenAnswerIsAbsentAndAnythingElseIsRetryable() throws Exception {
    for (int status : List.of(403, 404)) {
      Assertions.assertNull(sourceAnswering(status, bytes("{\"@id\":\"" + TEXT_ID + "\"}")).read(TEXT_ID));
    }
    byte[] oversized = new byte[ValueConstraintCommandSource.MAX_BYTES + 1];
    for (ValueConstraintCommandSource.Answer answer : List.of(
        new ValueConstraintCommandSource.Answer(500, bytes("{}")),
        new ValueConstraintCommandSource.Answer(200, null),
        new ValueConstraintCommandSource.Answer(200, oversized),
        new ValueConstraintCommandSource.Answer(200, bytes("[]")))) {
      ValueConstraintCommandSource source = new ValueConstraintCommandSource(COLLECTION, id -> true, id -> answer);
      SchemaBindingWrite.Refusal refusal = Assertions.assertThrows(SchemaBindingWrite.Refusal.class,
          () -> source.read(TEXT_ID), "status " + answer.status());
      Assertions.assertEquals(503, refusal.response.getStatus());
      Assertions.assertEquals("bindingVerificationUnavailable", reason(refusal.response));
    }
  }

  @Test
  public void schemaWritesPreserveOrdinaryYamlReaderDiagnosticsWithEitherBindingSetting() {
    SchemaBindingWrite write = new SchemaBindingWrite(id -> {
      throw new AssertionError("An ordinary YAML validation failure must not look up a definition");
    });
    for (boolean enabled : List.of(false, true)) {
      Response unknown = refused(400, null, () -> write.prepare(CedarResourceType.FIELD,
          "type: text-field\nname: Identifier\ndescripton: misspelled\n", true, enabled, null));
      String message = body(unknown).path("message").asText();
      Assertions.assertTrue(message.contains("unknown key") && message.contains("descripton"), message);

      Response explicitNull = refused(400, null, () -> write.prepare(CedarResourceType.TEMPLATE,
          "type: template\nname: Specimen\nid: null\n", true, enabled, null));
      String guidance = body(explicitNull).path("message").asText();
      Assertions.assertTrue(guidance.contains("omit the key") && guidance.contains("id"), guidance);
    }
  }

  @Test
  public void aReadableRevisionIsReturnedAndMustBeTheExactOneRequested() throws Exception {
    ObjectNode definition = definition(TEXT_ID, "published", "1.2.2");
    Assertions.assertEquals(definition, sourceAnswering(200, bytes(definition.toString())).read(TEXT_ID));

    // The artifact server answering with another revision's document does not satisfy the lookup.
    SchemaBindingWrite write = new SchemaBindingWrite(sourceAnswering(200, bytes(definition.toString())));
    Assertions.assertTrue(write.lookup(URI.create(NUMERIC_ID)).isEmpty());
    Assertions.assertTrue(write.lookup(URI.create(TEXT_ID)).isPresent());
  }

  // Bodies

  @Test
  public void documentsAreIdentifiedByTheirType() throws Exception {
    Assertions.assertTrue(ValueConstraintCommandBody.isValueConstraint(definition(TEXT_ID, "published", "1.2.2")));
    Assertions.assertTrue(ValueConstraintCommandBody.isValueConstraint(JsonMapper.STRICT_MAPPER.readTree(
        "{\"@type\": [\"" + CedarResourceType.AtType.VALUE_CONSTRAINT + "\"]}")));
    Assertions.assertFalse(ValueConstraintCommandBody.isValueConstraint(JsonMapper.STRICT_MAPPER.readTree("[]")));
    Assertions.assertFalse(ValueConstraintCommandBody.isValueConstraint(JsonMapper.STRICT_MAPPER.readTree(
        "{\"@type\": \"" + CedarResourceType.AtType.FIELD + "\"}")));

    Assertions.assertEquals(CedarResourceType.FIELD, kindOf(CedarResourceType.AtType.FIELD));
    Assertions.assertEquals(CedarResourceType.FIELD, kindOf(CedarResourceType.AtType.STATIC_FIELD));
    Assertions.assertEquals(CedarResourceType.ELEMENT, kindOf(CedarResourceType.AtType.ELEMENT));
    Assertions.assertEquals(CedarResourceType.TEMPLATE, kindOf(CedarResourceType.AtType.TEMPLATE));
    Assertions.assertNull(kindOf(CedarResourceType.AtType.VALUE_CONSTRAINT));
    Assertions.assertNull(ValueConstraintCommandBody.schemaKind(JsonMapper.STRICT_MAPPER.readTree("{}")));

    Assertions.assertTrue(ValueConstraintCommandBody.isValueConstraintYaml(MINIMAL_DEFINITION));
    Assertions.assertFalse(ValueConstraintCommandBody.isValueConstraintYaml("type: text-field\nname: A field\n"));
    refused(400, null, () -> ValueConstraintCommandBody.isValueConstraintYaml("type: [unclosed"));
  }

  @Test
  public void minimalYamlBecomesTheJsonACreateStores() throws Exception {
    String json = ValueConstraintCommandBody.yamlAsJson(MINIMAL_DEFINITION);
    Assertions.assertEquals(ArtifactYamlTranscoder.yamlToJsonString(MINIMAL_DEFINITION, CedarResourceType.VALUE_CONSTRAINT),
        json);
    JsonNode stored = JsonMapper.STRICT_MAPPER.readTree(json);
    Assertions.assertEquals(CedarResourceType.AtType.VALUE_CONSTRAINT, stored.path("@type").asText());
    Assertions.assertEquals("^SP-[A-Z0-9]+$", stored.at("/_valueConstraints/regex").asText());
  }

  @Test
  public void compactYamlIsRefusedWithAReason() {
    String compact = "type: value-constraint\nname: Compact\nid: " + TEXT_ID + "\ndatatype: xsd:string\n";
    Response refusal = refused(400, "compactBody", () -> ValueConstraintCommandBody.yamlAsJson(compact));
    Assertions.assertTrue(String.valueOf(body(refusal)).contains("compact"), String.valueOf(body(refusal)));
  }

  @Test
  public void aDefinitionTheModelRefusesIsRefusedAtTheOffendingKey() {
    ObjectNode flagged = definition(TEXT_ID, "published", "1.2.2");
    ((ObjectNode) flagged.get("_valueConstraints")).put("requiredValue", true);
    Response forbidden = refused(400, "forbidden-definition-key", () -> ValueConstraintCommandBody.normalized(flagged));
    Assertions.assertEquals("/_valueConstraints/requiredValue", parameter(forbidden, "path"));

    ObjectNode misspelled = definition(TEXT_ID, "published", "1.2.2");
    ((ObjectNode) misspelled.get("_valueConstraints")).put("minLenght", 2);
    refused(400, "unknown-key", () -> ValueConstraintCommandBody.normalized(misspelled));

    ObjectNode untyped = definition(TEXT_ID, "published", "1.2.2");
    ((ObjectNode) untyped.get("_valueConstraints")).remove("datatype");
    refused(400, "missing-datatype", () -> ValueConstraintCommandBody.normalized(untyped));

    refused(400, "forbidden-definition-key",
        () -> ValueConstraintCommandBody.yamlAsJson(MINIMAL_DEFINITION + "default: SP-A12\n"));
  }

  @Test
  public void aReadableDefinitionKeepsItsRulesInEveryForm() {
    ObjectNode definition = definition(TEXT_ID, "published", "1.2.2");
    ObjectNode normalized = ValueConstraintCommandBody.normalized(definition);
    Assertions.assertEquals(definition, normalized, "a stored definition is rendered as it was read");

    String full = ValueConstraintCommandBody.yaml(normalized, false);
    String compact = ValueConstraintCommandBody.yaml(normalized, true);
    Assertions.assertEquals(ArtifactYamlTranscoder.jsonToYaml(normalized, CedarResourceType.VALUE_CONSTRAINT, false), full);
    Assertions.assertEquals(ArtifactYamlTranscoder.jsonToYaml(normalized, CedarResourceType.VALUE_CONSTRAINT, true), compact);
    Assertions.assertNotEquals(full, compact, "the compact form leaves out the system-recorded keys");
    for (String yaml : List.of(full, compact)) {
      Assertions.assertTrue(yaml.contains("minLength") && yaml.contains("maxLength") && yaml.contains("regex"), yaml);
    }
  }

  @Test
  public void theOutputFollowsTheFormatThenTheAcceptHeader() {
    Optional<MediaType> json = Optional.of(MediaType.APPLICATION_JSON_TYPE);
    Optional<MediaType> yaml = Optional.of(ArtifactYamlTranscoder.APPLICATION_YAML_TYPE);
    Assertions.assertEquals(ValueConstraintCommandBody.Output.JSONLD, output(null, null, json));
    Assertions.assertEquals(ValueConstraintCommandBody.Output.JSONLD, output("", null, json));
    Assertions.assertEquals(ValueConstraintCommandBody.Output.JSONLD, output("jsonld", null, yaml));
    Assertions.assertEquals(ValueConstraintCommandBody.Output.JSON, output("json", null, yaml));
    Assertions.assertEquals(ValueConstraintCommandBody.Output.YAML, output("yaml", null, json));
    Assertions.assertEquals(ValueConstraintCommandBody.Output.YAML, output(null, null, yaml));
    Assertions.assertEquals(ValueConstraintCommandBody.Output.YAML, output("yaml", false, json));
    Assertions.assertEquals(ValueConstraintCommandBody.Output.COMPACT_YAML, output("yaml", true, json));
    Assertions.assertEquals(ValueConstraintCommandBody.Output.COMPACT_YAML, output(null, true, yaml));

    refused(406, "noRdfForm", () -> output("rdf-nquad", null, json));
    refused(400, "compactNeedsYaml", () -> output("json", true, json));
    refused(400, "compactNeedsYaml", () -> output(null, true, json));
    Response unknown = refused(400, null, () -> output("turtle", null, json));
    Assertions.assertEquals("unknownInstanceOutputFormat", body(unknown).path("errorKey").asText(), body(unknown).toString());
    refused(406, null, () -> output(null, null, Optional.empty()));
  }

  // Bindings, through the write path's own checks

  @Test
  public void yamlIsMaterializedFromTheExactPublishedRevision() throws Exception {
    String prepared = bindingWrite(true).prepare(CedarResourceType.FIELD, boundField(TEXT_ID, "1.2.2"), true, true, null);
    JsonNode field = JsonMapper.STRICT_MAPPER.readTree(prepared);
    Assertions.assertEquals(TEXT_ID, field.at("/_valueConstraintRef/id").asText(), prepared);
    Assertions.assertEquals("1.2.2", field.at("/_valueConstraintRef/version").asText(), prepared);
    Assertions.assertEquals(6, field.at("/_valueConstraints/minLength").asInt(), prepared);
    Assertions.assertEquals(16, field.at("/_valueConstraints/maxLength").asInt(), prepared);
    Assertions.assertEquals("^SP-[A-Z0-9]+$", field.at("/_valueConstraints/regex").asText(), prepared);

    // The materialized JSON passes the same checks, and its rules can not be altered.
    Assertions.assertEquals(prepared, bindingWrite(true).prepare(CedarResourceType.FIELD, prepared, false, true, null));
    ValueConstraintCommandBody.requireResolved(CedarResourceType.FIELD, (ObjectNode) field);
    ObjectNode altered = ((ObjectNode) field).deepCopy();
    ((ObjectNode) altered.get("_valueConstraints")).put("minLength", 5);
    refused(400, "snapshot-mismatch",
        () -> bindingWrite(true).prepare(CedarResourceType.FIELD, altered.toString(), false, true, null));
  }

  @Test
  public void aBindingToAnythingButAReadablePublishedRevisionIsRefused() {
    refused(400, "version-mismatch",
        () -> bindingWrite(true).prepare(CedarResourceType.FIELD, boundField(TEXT_ID, "1.2.3"), true, true, null));
    refused(400, "not-published",
        () -> bindingWrite(true).prepare(CedarResourceType.FIELD, boundField(DRAFT_ID, "0.0.1"), true, true, null));
    refused(400, "incompatible-datatype",
        () -> bindingWrite(true).prepare(CedarResourceType.FIELD, boundField(NUMERIC_ID, "1.3.3"), true, true, null));

    // Missing, hidden and foreign revisions answer alike, and say nothing about the revision.
    String missing = COLLECTION + "10000000-0000-4000-8000-000000000099";
    List<Response> hidden = List.of(
        refused(403, "dependency-unavailable",
            () -> bindingWrite(true).prepare(CedarResourceType.FIELD, boundField(missing, "1.2.2"), true, true, null)),
        refused(403, "dependency-unavailable",
            () -> bindingWrite(false).prepare(CedarResourceType.FIELD, boundField(TEXT_ID, "1.2.2"), true, true, null)),
        refused(403, "dependency-unavailable", () -> bindingWrite(true).prepare(CedarResourceType.FIELD,
            boundField("https://elsewhere.example/value-constraints/10000000-0000-4000-8000-000000000001", "1.2.2"),
            true, true, null)));
    for (Response refusal : hidden) {
      Assertions.assertFalse(body(refusal).toString().contains("Specimen identifier"), body(refusal).toString());
    }
  }

  @Test
  public void withBindingWritesDisabledABindingIsRefusedAndAnOrdinaryFieldIsNot() throws Exception {
    refused(403, "bindingWritesDisabled",
        () -> bindingWrite(true).prepare(CedarResourceType.FIELD, boundField(TEXT_ID, "1.2.2"), true, false, null));

    String ordinary = "type: text-field\nname: Ordinary field\nminLength: 2\n";
    Assertions.assertEquals(ArtifactYamlTranscoder.yamlToJsonString(ordinary, CedarResourceType.FIELD),
        bindingWrite(true).prepare(CedarResourceType.FIELD, ordinary, true, false, null));
    String ordinaryJson = ArtifactYamlTranscoder.yamlToJsonString(ordinary, CedarResourceType.FIELD);
    Assertions.assertSame(ordinaryJson, bindingWrite(true).prepare(CedarResourceType.FIELD, ordinaryJson, false, false, null),
        "an unbound JSON body is forwarded as submitted");
  }

  @Test
  public void aBindingWithoutItsRulesCanNotBeConvertedAsIfUnconstrained() throws Exception {
    ObjectNode field = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        bindingWrite(true).prepare(CedarResourceType.FIELD, boundField(TEXT_ID, "1.2.2"), true, true, null));
    ObjectNode stripped = field.deepCopy();
    ObjectNode rules = (ObjectNode) stripped.get("_valueConstraints");
    for (String key : List.of("minLength", "maxLength", "regex")) rules.remove(key);
    Response refusal = refused(400, null, () -> {
      bindingWrite(true).prepare(CedarResourceType.FIELD, stripped.toString(), false, true, null);
      ValueConstraintCommandBody.requireResolved(CedarResourceType.FIELD, stripped);
    });
    String reason = reason(refusal);
    Assertions.assertTrue(reason != null
        && Set.of("snapshot-mismatch", "unresolved-reference", "malformed-snapshot").contains(reason),
        body(refusal).toString());
  }

  private static ObjectNode publishedDefinition(String rules) {
    return fullJson("""
        type: value-constraint
        name: Shared measurement
        description: Rules for the visit.
        id: %s
        version: 1.2.2
        status: published
        modelVersion: 1.7.0
        %s
        """.formatted(TEXT_ID, rules));
  }

  private static SchemaBindingWrite publishedRules(String rules) {
    ObjectNode definition = publishedDefinition(rules);
    return new SchemaBindingWrite(id -> definition.deepCopy());
  }

  @Test
  void booleanFieldsShareOnlyTheDatatypeAndPinTheirOwnRevision() {
    String yaml = """
        type: template
        name: Storage
        children:
          - key: Sample
            type: element
            name: Sample
            children:
              - key: Frozen
                type: boolean-field
                name: Frozen
                language: en
                constraint:
                  id: %s
                  version: 1.2.2
                default: false
                configuration:
                  required: true
              - key: Thawed
                type: boolean-field
                name: Décongelé
                language: fr
                constraint:
                  id: %s
                  version: 1.2.2
                default: true
        """.formatted(TEXT_ID, TEXT_ID);
    String rules = "datatype: xsd:boolean";
    var write = publishedRules(rules);
    var kind = CedarResourceType.TEMPLATE;
    ObjectNode original = json(write.prepare(kind, yaml, true, true, null));
    JsonNode element = original.at("/properties/Sample");
    JsonNode frozen = element.at("/properties/Frozen");
    JsonNode thawed = element.at("/properties/Thawed");
    for (JsonNode schema : List.of(original, element, frozen, thawed)) {
      Assertions.assertEquals("1.7.0", schema.path("schema:schemaVersion").textValue());
    }
    for (JsonNode field : List.of(frozen, thawed)) {
      Assertions.assertEquals("boolean", field.at("/_ui/inputType").textValue());
      Assertions.assertEquals("xsd:boolean", field.at("/_valueConstraints/booleanType").textValue());
      Assertions.assertEquals(TEXT_ID, field.at("/_valueConstraintRef/id").textValue());
      Assertions.assertEquals("1.2.2", field.at("/_valueConstraintRef/version").textValue());
      Assertions.assertEquals(JsonMapper.STRICT_MAPPER.createArrayNode().add("boolean").add("null"),
          field.at("/properties/@value/type"));
      Assertions.assertEquals(JsonMapper.STRICT_MAPPER.createArrayNode().add("@value").add("@type"),
          field.path("required"));
    }
    Assertions.assertEquals("Frozen", frozen.path("schema:name").textValue());
    Assertions.assertEquals("Décongelé", thawed.path("schema:name").textValue());
    Assertions.assertEquals("en", frozen.at("/@context/@language").textValue());
    Assertions.assertEquals("fr", thawed.at("/@context/@language").textValue());
    Assertions.assertEquals(BooleanNode.FALSE, frozen.at("/_valueConstraints/defaultValue"));
    Assertions.assertEquals(BooleanNode.TRUE, thawed.at("/_valueConstraints/defaultValue"));
    Assertions.assertEquals(BooleanNode.TRUE, frozen.at("/_valueConstraints/requiredValue"));
    Assertions.assertEquals(BooleanNode.FALSE, thawed.at("/_valueConstraints/requiredValue"));

    String nextId = COLLECTION + "10000000-0000-4000-8000-000000000097";
    ObjectNode next = publishedDefinition(rules).put("@id", nextId).put("pav:version", "1.2.3");
    var successor = new SchemaBindingWrite(id -> next.deepCopy());
    String changed = yaml.replace(TEXT_ID, nextId).replace("1.2.2", "1.2.3");
    ObjectNode rebound = json(successor.prepare(kind, changed, true, true, original));
    Assertions.assertEquals(nextId, rebound.at("/properties/Sample/properties/Frozen/_valueConstraintRef/id").textValue());
    Assertions.assertEquals(TEXT_ID, frozen.at("/_valueConstraintRef/id").textValue());
    refused(400, null, () -> successor.prepare(kind, changed.replace("default: false", "default: 'false'"), true, true, original));
    refused(400, null, () -> publishedRules("datatype: xsd:string").prepare(kind, yaml, true, true, null));
    refused(403, "dependency-unavailable", () -> bindingWrite(false).prepare(kind, original.toString(), false, true, null));
  }

  @Test
  void booleanWritesRejectCoercionAndForgedRules() {
    String inline = "type: boolean-field\nname: Frozen\ndatatype: xsd:boolean\n";
    String bound = boundField(TEXT_ID, "1.2.2").replace("text-field", "boolean-field");
    var write = publishedRules("datatype: xsd:boolean");
    var kind = CedarResourceType.FIELD;
    ObjectNode field = json(write.prepare(kind, inline, true, true, null));
    Assertions.assertEquals("1.6.0", field.path("schema:schemaVersion").textValue());
    Assertions.assertFalse(field.has("_valueConstraintRef"));
    Assertions.assertFalse(field.path("_valueConstraints").has("defaultValue"));
    for (String base : List.of(inline, bound)) {
      for (String bad : List.of("0", "1", "null", "'true'", "'false'", "yes", "no", "on", "off")) {
        refused(400, null, () -> write.prepare(kind, base + "default: " + bad + "\n", true, true, null));
      }
    }
    refused(400, "version-mismatch", () -> write.prepare(kind, bound.replace("1.2.2", "1.2.3"), true, true, null));
    ObjectNode draft = publishedDefinition("datatype: xsd:boolean").put("bibo:status", "bibo:draft");
    refused(400, "not-published", () -> new SchemaBindingWrite(id -> draft).prepare(kind, bound, true, true, null));
    refused(403, "dependency-unavailable", () -> new SchemaBindingWrite(id -> null).prepare(kind, bound, true, true, null));
    refused(403, "bindingWritesDisabled", () -> write.prepare(kind, bound, true, false, null));
    ObjectNode stored = json(write.prepare(kind, bound + "default: false\n", true, true, null));
    stored.put("@id", "https://repo.metadatacenter.org/template-fields/40000000-0000-4000-8000-000000000143");
    var revoked = bindingWrite(false);
    Assertions.assertEquals(stored.toString(), revoked.prepare(kind, stored.toString(), false, true, stored.deepCopy()));
    ObjectNode forged = stored.deepCopy();
    forged.withObject("/_valueConstraints").put("booleanType", "xsd:string");
    refused(400, null, () -> revoked.prepare(kind, forged.toString(), false, true, stored));
    ObjectNode invalid = stored.deepCopy();
    invalid.withObject("/_valueConstraints").put("defaultValue", "false");
    refused(400, null, () -> write.prepare(kind, invalid.toString(), false, true, stored));
  }

  @Test
  void durationProjectionPinsRulesAndKeepsLocalDefaults() {
    String rules = "datatype: xsd:duration\nminValue: PT0S\ncoarsestGranularity: hour\nfinestGranularity: minute";
    String yaml = boundField(TEXT_ID, "1.2.2").replace("text-field", "duration-field") + "default: PT90M\n";
    ObjectNode definition = publishedDefinition(rules);
    AtomicBoolean readable = new AtomicBoolean(true);
    List<String> reads = new ArrayList<>();
    var source = new ValueConstraintCommandSource(COLLECTION, id -> readable.get(), id -> {
      reads.add(id.getId());
      return new ValueConstraintCommandSource.Answer(200, bytes(definition.toString()));
    });
    SchemaBindingWrite write = new SchemaBindingWrite(source);
    ObjectNode field = json(write.prepare(CedarResourceType.FIELD, yaml, true, true, null));
    Assertions.assertEquals("1.7.0", field.path("schema:schemaVersion").asText());
    Assertions.assertEquals("duration", field.at("/_ui/inputType").asText());
    Assertions.assertEquals(TEXT_ID, field.at("/_valueConstraintRef/id").asText());
    Assertions.assertEquals("1.2.2", field.at("/_valueConstraintRef/version").asText());
    ObjectNode snapshot = (ObjectNode) field.path("_valueConstraints");
    Assertions.assertEquals("xsd:duration", snapshot.path("durationType").asText());
    Assertions.assertEquals("PT0S", snapshot.path("minValue").asText());
    Assertions.assertEquals("hour", snapshot.path("coarsestGranularity").asText());
    Assertions.assertEquals("minute", snapshot.path("finestGranularity").asText());
    Assertions.assertEquals("PT90M", snapshot.path("defaultValue").asText());
    for (boolean compact : List.of(false, true)) {
      String exported = ArtifactYamlTranscoder.jsonToYaml(field, CedarResourceType.FIELD, compact);
      Assertions.assertTrue(exported.contains(TEXT_ID) && exported.contains("PT90M"), exported);
      Assertions.assertFalse(exported.contains("minValue") || exported.contains("Granularity"), exported);
    }
    refused(403, "dependency-unavailable", () -> bindingWrite(false).prepare(CedarResourceType.FIELD, yaml, true, true, null));
    refused(400, "version-mismatch", () -> write.prepare(CedarResourceType.FIELD, yaml.replace("1.2.2", "1.2.3"), true, true, null));
    refused(400, null, () -> write.prepare(CedarResourceType.FIELD, yaml.replace("PT90M", "PT30S"), true, true, null));
    refused(400, null, () -> write.prepare(CedarResourceType.FIELD, yaml + "minValue: PT0S\n", true, true, null));
    field.put("@id", "https://repo.metadatacenter.org/template-fields/40000000-0000-4000-8000-000000000143");
    ObjectNode retained = field.deepCopy();
    // A collaborator who loses read access can retain this use but cannot create another one.
    Assertions.assertTrue(reads.contains(TEXT_ID));
    reads.clear();
    readable.set(false);
    SchemaBindingWrite offline = new SchemaBindingWrite(source);
    refused(403, "dependency-unavailable", () -> offline.prepare(CedarResourceType.FIELD, yaml, true, true, null));
    Assertions.assertEquals(field.toString(), offline.prepare(CedarResourceType.FIELD, field.toString(), false, true, retained));
    snapshot.put("finestGranularity", "second");
    refused(400, "snapshot-mismatch", () -> publishedRules(rules).prepare(CedarResourceType.FIELD, field.toString(), false, true, null));
    refused(400, "snapshot-mismatch", () -> offline.prepare(CedarResourceType.FIELD, field.toString(), false, true, retained));
    Assertions.assertTrue(reads.isEmpty(), "revoked source was fetched");
  }

  @Test
  void temporalProjectionDistinguishesSharedRulesFromLegacyFieldSettings() {
    String yaml = boundField(TEXT_ID, "1.2.2").replace("text-field", "temporal-field") + "inputTimeFormat: 24h\n";
    SchemaBindingWrite shared = publishedRules("datatype: xsd:time\ngranularity: minute\ntimezoneEnabled: false");
    ObjectNode field = json(shared.prepare(CedarResourceType.FIELD, yaml, true, true, null));
    Assertions.assertEquals("24h", field.at("/_ui/inputTimeFormat").asText());
    Assertions.assertFalse(field.path("_ui").has("timezoneEnabled"));
    Assertions.assertEquals("minute", field.at("/_valueConstraints/temporalGranularity").asText());
    Assertions.assertEquals(Boolean.FALSE, field.at("/_valueConstraints/timezoneEnabled").booleanValue());
    Assertions.assertTrue(field.at("/_valueConstraints/timezoneEnabled").isBoolean());
    String exported = ArtifactYamlTranscoder.jsonToYaml(field, CedarResourceType.FIELD, false);
    Assertions.assertFalse(exported.contains("granularity:") || exported.contains("timezoneEnabled:"), exported);
    ((ObjectNode) field.path("_valueConstraints")).put("timezoneEnabled", true);
    refused(400, "snapshot-mismatch", () -> shared.prepare(CedarResourceType.FIELD, field.toString(), false, true, null));

    SchemaBindingWrite legacy = publishedRules("datatype: xsd:time");
    for (String precision : List.of("second", "minute")) {
      String local = yaml + "granularity: " + precision + "\ntimezoneEnabled: false\n";
      ObjectNode old = json(legacy.prepare(CedarResourceType.FIELD, local, true, true, null));
      Assertions.assertEquals(precision, old.at("/_ui/temporalGranularity").asText());
      Assertions.assertEquals(Boolean.FALSE, old.at("/_ui/timezoneEnabled").booleanValue());
      Assertions.assertTrue(old.at("/_ui/timezoneEnabled").isBoolean());
      Assertions.assertFalse(old.path("_valueConstraints").has("temporalGranularity"));
      Assertions.assertFalse(old.path("_valueConstraints").has("timezoneEnabled"));
      String legacyYaml = ArtifactYamlTranscoder.jsonToYaml(old, CedarResourceType.FIELD, false);
      Assertions.assertTrue(legacyYaml.contains("timezoneEnabled: false"), legacyYaml);
      Assertions.assertFalse(legacyYaml.contains("inputTimeZone:"), legacyYaml);
    }
  }

  // Fixtures and assertions

  /** A write over a fixed set of revisions; {@code readable} says whether the caller may read any of them. */
  private static SchemaBindingWrite bindingWrite(boolean readable) {
    Map<String, ObjectNode> revisions = new HashMap<>();
    revisions.put(TEXT_ID, definition(TEXT_ID, "published", "1.2.2"));
    revisions.put(DRAFT_ID, definition(DRAFT_ID, "draft", "0.0.1"));
    revisions.put(NUMERIC_ID, numericDefinition());
    return new SchemaBindingWrite(new ValueConstraintCommandSource(COLLECTION, id -> readable, id -> {
      ObjectNode revision = revisions.get(id.getId());
      return revision == null ? new ValueConstraintCommandSource.Answer(404, null)
          : new ValueConstraintCommandSource.Answer(200, bytes(revision.toString()));
    }));
  }

  private static ValueConstraintCommandSource sourceAnswering(int status, byte[] body) {
    return new ValueConstraintCommandSource(COLLECTION, id -> true,
        id -> new ValueConstraintCommandSource.Answer(status, body));
  }

  private static ObjectNode definition(String id, String status, String version) {
    return fullJson(TEXT_DEFINITION.formatted(id, status, version));
  }

  private static ObjectNode numericDefinition() {
    return fullJson(NUMERIC_DEFINITION.formatted(NUMERIC_ID));
  }

  /** The JSON a full YAML definition is stored as, converted as a create converts it. */
  private static ObjectNode fullJson(String yaml) {
    try {
      return json(ArtifactYamlTranscoder.yamlToJsonString(yaml, CedarResourceType.VALUE_CONSTRAINT));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private static String boundField(String id, String version) {
    return BOUND_FIELD.formatted(id, version);
  }

  private static CedarResourceType kindOf(String atType) throws IOException {
    return ValueConstraintCommandBody.schemaKind(JsonMapper.STRICT_MAPPER.readTree("{\"@type\": \"" + atType + "\"}"));
  }

  private static ValueConstraintCommandBody.Output output(String format, Boolean compact, Optional<MediaType> negotiated) {
    return ValueConstraintCommandBody.output(Optional.ofNullable(format), Optional.ofNullable(compact), negotiated);
  }

  private static Response refused(int status, String reason, Executable action) {
    SchemaBindingWrite.Refusal refusal = Assertions.assertThrows(SchemaBindingWrite.Refusal.class, action);
    Assertions.assertEquals(status, refusal.response.getStatus(), String.valueOf(body(refusal.response)));
    if (reason != null) {
      Assertions.assertEquals(reason, reason(refusal.response), String.valueOf(body(refusal.response)));
    }
    return refusal.response;
  }

  private static String reason(Response response) {
    return parameter(response, "errorReasonKey");
  }

  private static String parameter(Response response, String name) {
    JsonNode value = body(response).findValue(name);
    return value == null ? null : value.asText();
  }

  private static JsonNode body(Response response) {
    Object entity = response.getEntity();
    try {
      return entity instanceof String text ? JsonMapper.STRICT_MAPPER.readTree(text)
          : JsonMapper.MAPPER.valueToTree(entity);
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

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
