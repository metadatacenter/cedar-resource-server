package org.metadatacenter.cedar.resource.resources;

import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;
import org.metadatacenter.util.test.TestHttpClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The validation and conversion commands for value constraints and for schemas that bind one, over HTTP, with
 * the workspace graph embedded and the artifact server replaced by a stub.
 *
 * <p>Neither command stores anything, so every case checks that the stub received no write. A binding is
 * accepted only to an exact published revision the caller can read, and the stub records every read it serves,
 * so a refusal for a caller without access is shown never to have fetched the revision.
 *
 * <p>The definition and binding switches belong to the deployment. Cases that need one on set it for the call,
 * and both are restored after every case.
 */
@Tag("integration")
public class ValueConstraintCommandResourceTest {

  private static final String COLLECTION = "/value-constraints/";
  private static final String JSON = "application/json";
  private static final String YAML = "application/yaml";

  private static final String MINIMAL_DEFINITION = """
      type: value-constraint
      name: Specimen identifier
      description: Study specimen codes begin with SP-.
      datatype: xsd:string
      minLength: 6
      maxLength: 16
      regex: '^SP-[A-Z0-9]+$'
      """;

  private static final String PUBLISHED_DEFINITION = """
      type: value-constraint
      name: Specimen identifier
      description: Study specimen codes begin with SP-.
      id: %s
      status: published
      version: 1.2.2
      modelVersion: 1.7.0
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

  private static final Map<String, ObjectNode> STORED = new ConcurrentHashMap<>();
  private static final AtomicInteger REVISIONS = new AtomicInteger();
  /** Every write the stub received, other than the creates made by the fixtures. */
  private static final List<String> WRITES = new CopyOnWriteArrayList<>();
  /** Every value constraint the stub was asked to read. */
  private static final List<String> READS = new CopyOnWriteArrayList<>();
  /** The last body the stub was asked to validate. */
  private static final AtomicReference<JsonNode> VALIDATED = new AtomicReference<>();

  private static HttpServer artifactServer;

  static {
    try {
      artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException("Could not bind the stub artifact server", e);
    }
    artifactServer.createContext("/", ValueConstraintCommandResourceTest::handleArtifactRequest);
    artifactServer.start();

    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0",
        "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1",
        "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
        "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifactServer.getAddress().getPort()),
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1",
        "CEDAR_OPENSEARCH_REST_PORT", "1"));
  }

  private static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static CedarConfig cedarConfig;
  private static String ownerAuth;
  private static String strangerAuth;
  private static FolderServiceSession ownerFolderSession;
  private static String publishedId;
  private static String draftId;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    ownerAuth = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    strangerAuth = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);

    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        ClassScopedSearchPermissionServices.open(cedarConfig));

    CedarRequestContext ownerContext = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    ownerFolderSession = CedarDataServices.getInstance().getFolderServiceSession(ownerContext);

    draftId = createdValueConstraint();
    publishedId = createdValueConstraint();
    // Publish the second one in both stores at 1.2.2, as the publication command would.
    ownerFolderSession.updateArtifactById(CedarValueConstraintId.build(publishedId), CedarResourceType.VALUE_CONSTRAINT,
        Map.of(NodeProperty.PUBLICATION_STATUS, "bibo:published", NodeProperty.VERSION, "1.2.2"));
    STORED.put(publishedId, (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(ArtifactYamlTranscoder.yamlToJsonString(
        PUBLISHED_DEFINITION.formatted(publishedId), CedarResourceType.VALUE_CONSTRAINT)));
  }

  @AfterAll
  public static void oneTimeTearDown() {
    switches(false, false);
    SERVER.after();
    artifactServer.stop(0);
  }

  @AfterEach
  public void restoreTheDeploymentSwitches() {
    switches(false, false);
    VALIDATED.set(null);
  }

  private static void switches(boolean definitionWrites, boolean bindingWrites) {
    try {
      JsonMapper.MAPPER.updateValue(cedarConfig.getValueConstraintFeatures(),
          Map.of("definitionWrites", definitionWrites, "bindingWrites", bindingWrites));
    } catch (IOException ex) {
      throw new AssertionError(ex);
    }
  }

  // Standalone definitions: validation

  @Test
  public void aYamlDefinitionIsValidatedAsTheJsonACreateWouldStore() throws Exception {
    int writes = WRITES.size();
    HttpResponse<String> answer = send("/artifact-validations/value-constraint", MINIMAL_DEFINITION, ownerAuth, YAML, JSON);
    Assertions.assertEquals(200, answer.statusCode(), answer.body());
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(
            ArtifactYamlTranscoder.yamlToJsonString(MINIMAL_DEFINITION, CedarResourceType.VALUE_CONSTRAINT)),
        VALIDATED.get());
    Assertions.assertEquals(writes, WRITES.size(), "validation wrote to the artifact server: " + WRITES);
  }

  @Test
  public void aCompactOrInvalidYamlDefinitionIsRefusedBeforeValidation() throws Exception {
    String compact = "type: value-constraint\nname: Compact\nid: " + publishedId + "\ndatatype: xsd:string\n";
    assertRefused(send("/artifact-validations/value-constraint", compact, ownerAuth, YAML, JSON), 400, "compactBody");
    assertRefused(send("/artifact-validations/value-constraint", MINIMAL_DEFINITION + "default: SP-A12\n", ownerAuth,
        YAML, JSON), 400, "forbidden-definition-key");
    Assertions.assertNull(VALIDATED.get(), "a refused body reached the validator");
  }

  @Test
  public void anUnauthenticatedCallerCanNeitherValidateNorConvert() throws Exception {
    Assertions.assertEquals(401, send("/artifact-validations/value-constraint", MINIMAL_DEFINITION, null, YAML, JSON)
        .statusCode());
    Assertions.assertEquals(401, send("/artifact-conversions?format=yaml", MINIMAL_DEFINITION, null, YAML, null)
        .statusCode());
    Assertions.assertNull(VALIDATED.get());
  }

  // Standalone definitions: conversion

  @Test
  public void aDefinitionConvertsToEachSupportedFormWithoutStoringAnything() throws Exception {
    int writes = WRITES.size();
    JsonNode stored = JsonMapper.STRICT_MAPPER.readTree(
        ArtifactYamlTranscoder.yamlToJsonString(MINIMAL_DEFINITION, CedarResourceType.VALUE_CONSTRAINT));

    HttpResponse<String> jsonLd = send("/artifact-conversions", MINIMAL_DEFINITION, ownerAuth, YAML, null);
    Assertions.assertEquals(200, jsonLd.statusCode(), jsonLd.body());
    Assertions.assertEquals(stored, JsonMapper.STRICT_MAPPER.readTree(jsonLd.body()));

    ObjectNode full = STORED.get(publishedId);
    HttpResponse<String> yaml = send("/artifact-conversions?format=yaml", full.toString(), ownerAuth, JSON, null);
    Assertions.assertEquals(200, yaml.statusCode(), yaml.body());
    Assertions.assertEquals(ArtifactYamlTranscoder.jsonToYaml(full, CedarResourceType.VALUE_CONSTRAINT, false), yaml.body());
    Assertions.assertTrue(yaml.headers().firstValue("Content-Type").orElse("").contains("yaml"));

    HttpResponse<String> compact = send("/artifact-conversions?format=yaml&compact=true", full.toString(), ownerAuth,
        JSON, null);
    Assertions.assertEquals(200, compact.statusCode(), compact.body());
    Assertions.assertEquals(ArtifactYamlTranscoder.jsonToYaml(full, CedarResourceType.VALUE_CONSTRAINT, true),
        compact.body());

    HttpResponse<String> negotiated = send("/artifact-conversions", full.toString(), ownerAuth, JSON, YAML);
    Assertions.assertEquals(200, negotiated.statusCode(), negotiated.body());
    Assertions.assertEquals(yaml.body(), negotiated.body(), "without format, Accept selects YAML");

    // The full YAML converts back to the same definition.
    HttpResponse<String> back = send("/artifact-conversions", yaml.body(), ownerAuth, YAML, JSON);
    Assertions.assertEquals(200, back.statusCode(), back.body());
    Assertions.assertEquals(full, JsonMapper.STRICT_MAPPER.readTree(back.body()));

    Assertions.assertEquals(writes, WRITES.size(), "conversion wrote to the artifact server: " + WRITES);
    Assertions.assertNull(VALIDATED.get());
  }

  @Test
  public void aConversionTheDefinitionCanNotSupportIsRefusedWithAReason() throws Exception {
    String full = STORED.get(publishedId).toString();
    assertRefused(send("/artifact-conversions?format=rdf-nquad", full, ownerAuth, JSON, null), 406, "noRdfForm");
    assertRefused(send("/artifact-conversions?format=json&compact=true", full, ownerAuth, JSON, null), 400,
        "compactNeedsYaml");

    ObjectNode misspelled = STORED.get(publishedId).deepCopy();
    ((ObjectNode) misspelled.get("_valueConstraints")).put("minLenght", 2);
    assertRefused(send("/artifact-conversions", misspelled.toString(), ownerAuth, JSON, null), 400, "unknown-key");

    String compactBody = "type: value-constraint\nname: Compact\nid: " + publishedId + "\ndatatype: xsd:string\n";
    assertRefused(send("/artifact-conversions", compactBody, ownerAuth, YAML, null), 400, "compactBody");

    assertRefused(send("/artifact-conversions", "type: text-field\nname: A field\n", ownerAuth, YAML, null), 415,
        "yamlConversionUnsupported");

    for (String format : List.of("json", "jsonld", "rdf-nquad")) {
      for (String nonObject : List.of("[]", "123", "null", "\"text\"")) {
        HttpResponse<String> resp = send("/artifact-conversions?format=" + format, nonObject, ownerAuth, JSON, null);
        Assertions.assertEquals(400, resp.statusCode(), "format=" + format + " body=" + nonObject + ": " + resp.body());
      }
    }
    HttpResponse<String> remoteCtx = send("/artifact-conversions?format=rdf-nquad",
        "{\"@context\":\"https://example.invalid/ctx.jsonld\",\"@id\":\"https://example.org/1\"}",
        ownerAuth, JSON, null);
    Assertions.assertEquals(400, remoteCtx.statusCode(), remoteCtx.body());
  }

  // Bound schemas

  @Test
  public void aBoundYamlFieldIsValidatedWithTheRulesOfTheExactPublishedRevision() throws Exception {
    switches(false, true);
    int writes = WRITES.size();
    HttpResponse<String> answer = send("/artifact-validations/field", BOUND_FIELD.formatted(publishedId, "1.2.2"),
        ownerAuth, YAML, JSON);
    Assertions.assertEquals(200, answer.statusCode(), answer.body());
    JsonNode validated = VALIDATED.get();
    Assertions.assertEquals(publishedId, validated.at("/_valueConstraintRef/id").asText(), String.valueOf(validated));
    Assertions.assertEquals("1.2.2", validated.at("/_valueConstraintRef/version").asText());
    Assertions.assertEquals(6, validated.at("/_valueConstraints/minLength").asInt());
    Assertions.assertEquals("^SP-[A-Z0-9]+$", validated.at("/_valueConstraints/regex").asText());
    Assertions.assertEquals(writes, WRITES.size());

    // The materialized JSON can be validated and converted. Its rules can not be altered.
    VALIDATED.set(null);
    HttpResponse<String> json = send("/artifact-validations/field", validated.toString(), ownerAuth, JSON, JSON);
    Assertions.assertEquals(200, json.statusCode(), json.body());
    Assertions.assertEquals(validated, VALIDATED.get());

    HttpResponse<String> converted = send("/artifact-conversions", validated.toString(), ownerAuth, JSON, null);
    Assertions.assertEquals(200, converted.statusCode(), converted.body());
    Assertions.assertEquals(validated, JsonMapper.STRICT_MAPPER.readTree(converted.body()));

    for (String target : List.of("/artifact-conversions?format=yaml", "/artifact-conversions?compact=true")) {
      HttpResponse<String> yaml = send(target, validated.toString(), ownerAuth, JSON, YAML);
      Assertions.assertEquals(200, yaml.statusCode(), yaml.body());
      Assertions.assertTrue(yaml.body().contains("constraint:") && yaml.body().contains(publishedId), yaml::body);
      Assertions.assertFalse(yaml.body().contains("regex:"));
    }
    assertRefused(send("/artifact-conversions?format=yaml", validated.toString(), strangerAuth, JSON, YAML),
        403, "dependency-unavailable");

    ObjectNode altered = validated.deepCopy();
    ((ObjectNode) altered.get("_valueConstraints")).put("minLength", 5);
    VALIDATED.set(null);
    assertRefused(send("/artifact-validations/field", altered.toString(), ownerAuth, JSON, JSON), 400,
        "snapshot-mismatch");
    assertRefused(send("/artifact-conversions", altered.toString(), ownerAuth, JSON, null), 400, "snapshot-mismatch");
    assertRefused(send("/artifact-conversions?format=yaml", altered.toString(), ownerAuth, JSON, YAML),
        400, "snapshot-mismatch");
    Assertions.assertNull(VALIDATED.get(), "an altered snapshot reached the validator");
    Assertions.assertEquals(writes, WRITES.size());
  }

  @Test
  public void aCallerWhoCanNotReadTheRevisionIsRefusedAsIfItWereMissing() throws Exception {
    switches(false, true);
    READS.clear();
    HttpResponse<String> hidden = send("/artifact-validations/field", BOUND_FIELD.formatted(publishedId, "1.2.2"),
        strangerAuth, YAML, JSON);
    String missing = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    HttpResponse<String> absent = send("/artifact-validations/field", BOUND_FIELD.formatted(missing, "1.2.2"),
        ownerAuth, YAML, JSON);

    assertRefused(hidden, 403, "dependency-unavailable");
    assertRefused(absent, 403, "dependency-unavailable");
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(hidden.body()).path("message"),
        JsonMapper.STRICT_MAPPER.readTree(absent.body()).path("message"), "hidden and missing answer alike");
    Assertions.assertFalse(hidden.body().contains("Specimen identifier"), hidden.body());
    Assertions.assertFalse(READS.contains(publishedId), "the stranger's request fetched the private revision");
    Assertions.assertNull(VALIDATED.get());
  }

  @Test
  public void aBindingToAnotherDeploymentIsNeverFetched() throws Exception {
    switches(false, true);
    READS.clear();
    String foreign = "https://elsewhere.example/value-constraints/10000000-0000-4000-8000-000000000001";
    assertRefused(send("/artifact-validations/field", BOUND_FIELD.formatted(foreign, "1.2.2"), ownerAuth, YAML, JSON),
        403, "dependency-unavailable");
    Assertions.assertEquals(List.of(), READS);
  }

  @Test
  public void aDraftOrAnotherVersionIsRefusedWithoutFallingBack() throws Exception {
    switches(false, true);
    assertRefused(send("/artifact-validations/field", BOUND_FIELD.formatted(draftId, "0.0.1"), ownerAuth, YAML, JSON),
        400, "not-published");
    assertRefused(send("/artifact-validations/field", BOUND_FIELD.formatted(publishedId, "1.2.3"), ownerAuth, YAML,
        JSON), 400, "version-mismatch");
    Assertions.assertNull(VALIDATED.get());
  }

  @Test
  public void withBindingWritesDisabledABindingIsRefused() throws Exception {
    assertRefused(send("/artifact-validations/field", BOUND_FIELD.formatted(publishedId, "1.2.2"), ownerAuth, YAML,
        JSON), 403, "bindingWritesDisabled");
    Assertions.assertNull(VALIDATED.get());
  }

  // Ordinary documents

  @Test
  public void anOrdinaryFieldIsValidatedAndConvertedAsBefore() throws Exception {
    String yaml = "type: text-field\nname: Ordinary field\nminLength: 2\n";
    String json = ArtifactYamlTranscoder.yamlToJsonString(yaml, CedarResourceType.FIELD);

    HttpResponse<String> fromYaml = send("/artifact-validations/field", yaml, ownerAuth, YAML, JSON);
    Assertions.assertEquals(200, fromYaml.statusCode(), fromYaml.body());
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(json), VALIDATED.get());

    HttpResponse<String> fromJson = send("/artifact-validations/field", json, ownerAuth, JSON, JSON);
    Assertions.assertEquals(200, fromJson.statusCode(), fromJson.body());
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(json), VALIDATED.get());

    HttpResponse<String> converted = send("/artifact-conversions", json, ownerAuth, JSON, null);
    Assertions.assertEquals(200, converted.statusCode(), converted.body());
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(json), JsonMapper.STRICT_MAPPER.readTree(converted.body()));

    // The unknown-format refusal predates value constraints and keeps its existing status.
    Assertions.assertNotEquals(200, send("/artifact-conversions?format=yaml", json, ownerAuth, JSON, null).statusCode(),
        "YAML output remains specific to value constraints");
  }

  // Fixtures

  private static String createdValueConstraint() throws Exception {
    switches(true, false);
    try {
      String body = ArtifactYamlTranscoder.yamlToJsonString(MINIMAL_DEFINITION, CedarResourceType.VALUE_CONSTRAINT);
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/value-constraints"))
          .header("Authorization", ownerAuth).header("Content-Type", JSON).header("Accept", JSON)
          .POST(HttpRequest.BodyPublishers.ofString(body)).build();
      HttpResponse<String> created = TestHttpClient.send(request);
      Assertions.assertEquals(201, created.statusCode(), created.body());
      return JsonMapper.STRICT_MAPPER.readTree(created.body()).path("@id").asText();
    } finally {
      switches(false, false);
    }
  }

  private static void assertRefused(HttpResponse<String> answer, int status, String reason) throws IOException {
    Assertions.assertEquals(status, answer.statusCode(), answer.body());
    JsonNode value = JsonMapper.STRICT_MAPPER.readTree(answer.body()).findValue("errorReasonKey");
    Assertions.assertEquals(reason, value == null ? null : value.asText(), answer.body());
  }

  private static HttpResponse<String> send(String path, String body, String auth, String contentType, String accept)
      throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path));
    if (auth != null) request.header("Authorization", auth);
    if (contentType != null) request.header("Content-Type", contentType);
    if (accept != null) request.header("Accept", accept);
    request.POST(HttpRequest.BodyPublishers.ofString(body));
    return TestHttpClient.send(request.build());
  }

  // The stub artifact server

  private static void handleArtifactRequest(HttpExchange exchange) throws IOException {
    byte[] requestBody = exchange.getRequestBody().readAllBytes();
    String method = exchange.getRequestMethod();
    String path = exchange.getRequestURI().getPath();

    if ("POST".equals(method) && path.startsWith("/artifact-validations/")) {
      VALIDATED.set(JsonMapper.STRICT_MAPPER.readTree(requestBody));
      respond(exchange, 200, "{\"validates\":\"true\",\"warnings\":[],\"errors\":[]}", null);
      return;
    }
    if ("POST".equals(method) && path.equals(COLLECTION.substring(0, COLLECTION.length() - 1))) {
      ObjectNode created = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      String minted = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
      created.put("@id", minted);
      if (!created.has("pav:version")) created.put("pav:version", "0.0.1");
      if (!created.has("bibo:status")) created.put("bibo:status", "bibo:draft");
      STORED.put(minted, created);
      respond(exchange, 201, created.toString(), minted);
      return;
    }
    if ("GET".equals(method) && path.startsWith(COLLECTION) && path.length() > COLLECTION.length()) {
      String id = cedarConfig.getLinkedDataUtil().resolveResourceId(CedarResourceType.VALUE_CONSTRAINT,
          URLDecoder.decode(path.substring(COLLECTION.length()), StandardCharsets.UTF_8));
      READS.add(id);
      ObjectNode stored = STORED.get(id);
      if (stored != null) {
        respond(exchange, 200, stored.toString(), null);
        return;
      }
    }
    if (!"GET".equals(method)) {
      WRITES.add(method + " " + path);
    }
    exchange.sendResponseHeaders(404, -1);
    exchange.close();
  }

  private static void respond(HttpExchange exchange, int status, String body, String location) throws IOException {
    byte[] payload = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.getResponseHeaders().set("ETag", "\"" + REVISIONS.incrementAndGet() + "\"");
    if (location != null) {
      exchange.getResponseHeaders().set("Location", location);
    }
    exchange.sendResponseHeaders(status, payload.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(payload);
    }
  }

  @Test
  void booleanCommandsPreserveFalseAndHidePrivateSources() throws Exception {
    String id = createdValueConstraint();
    ownerFolderSession.updateArtifactById(CedarValueConstraintId.build(id), CedarResourceType.VALUE_CONSTRAINT,
        Map.of(NodeProperty.PUBLICATION_STATUS, "bibo:published", NodeProperty.VERSION, "1.2.2"));
    String definition = """
        type: value-constraint
        name: Binary observation
        description: Private definition.
        id: %s
        status: published
        version: 1.2.2
        modelVersion: 1.7.0
        datatype: xsd:boolean
        """.formatted(id);
    STORED.put(id, (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        ArtifactYamlTranscoder.yamlToJsonString(definition, CedarResourceType.VALUE_CONSTRAINT)));
    switches(false, true);
    int writes = WRITES.size();
    String yaml = BOUND_FIELD.formatted(id, "1.2.2").replace("text-field", "boolean-field") + "default: false\n";
    READS.clear();
    assertRefused(send("/artifact-validations/field", yaml, strangerAuth, YAML, JSON), 403, "dependency-unavailable");
    Assertions.assertFalse(READS.contains(id));
    var result = send("/artifact-validations/field", yaml, ownerAuth, YAML, JSON);
    Assertions.assertEquals(200, result.statusCode(), result.body());
    JsonNode field = VALIDATED.get();
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree("false"), field.at("/_valueConstraints/defaultValue"));
    Assertions.assertEquals("xsd:boolean", field.at("/_valueConstraints/booleanType").textValue());
    for (String target : List.of("/artifact-conversions?format=yaml", "/artifact-conversions?compact=true")) {
      var output = send(target, field.toString(), ownerAuth, JSON, YAML);
      Assertions.assertEquals(200, output.statusCode(), output.body());
      Assertions.assertEquals(Boolean.FALSE, ArtifactSourceParser.yaml(output.body()).get("default"));
      Assertions.assertTrue(output.body().contains(id), output::body);
      Assertions.assertFalse(output.body().contains("datatype:") || output.body().contains("Private definition."));
    }
    Assertions.assertEquals(writes, WRITES.size());
  }

  @Test
  void privateDurationBindsForTheOwnerAndIsNeverFetchedForAStranger() throws Exception {
    String id = createdValueConstraint();
    ownerFolderSession.updateArtifactById(CedarValueConstraintId.build(id), CedarResourceType.VALUE_CONSTRAINT,
        Map.of(NodeProperty.PUBLICATION_STATUS, "bibo:published", NodeProperty.VERSION, "1.2.2"));
    String definition = """
        type: value-constraint
        name: Procedure duration
        description: Record elapsed minutes.
        id: %s
        status: published
        version: 1.2.2
        modelVersion: 1.7.0
        datatype: xsd:duration
        minValue: PT0S
        finestGranularity: minute
        """.formatted(id);
    STORED.put(id, (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        ArtifactYamlTranscoder.yamlToJsonString(definition, CedarResourceType.VALUE_CONSTRAINT)));
    switches(false, true);
    int writes = WRITES.size();
    String yaml = BOUND_FIELD.formatted(id, "1.2.2").replace("text-field", "duration-field");
    READS.clear();
    assertRefused(send("/artifact-validations/field", yaml, strangerAuth, YAML, JSON), 403, "dependency-unavailable");
    Assertions.assertFalse(READS.contains(id));
    for (String amount : List.of("PT1H30M", "PT90M")) {
      HttpResponse<String> response = send("/artifact-validations/field", yaml + "default: " + amount + "\n",
          ownerAuth, YAML, JSON);
      Assertions.assertEquals(200, response.statusCode(), response.body());
      JsonNode field = VALIDATED.get();
      Assertions.assertEquals(id, field.at("/_valueConstraintRef/id").asText());
      Assertions.assertEquals("xsd:duration", field.at("/_valueConstraints/durationType").asText());
      Assertions.assertEquals("minute", field.at("/_valueConstraints/finestGranularity").asText());
      Assertions.assertEquals(amount, field.at("/_valueConstraints/defaultValue").asText());
    }
    Assertions.assertEquals(writes, WRITES.size());
  }

  @Test
  public void submittedDefinitionsRequireNoStoredDefinitionPermissions() throws Exception {
    switches(false, true);
    var fixture = TestAuthUtil.getTestUser1(cedarConfig);
    var users = TestAuthUtil.getInMemoryUserService(cedarConfig);
    var id = CedarUserId.build(fixture.getId());
    var original = List.copyOf(fixture.getPermissions());
    var reduced = new java.util.ArrayList<>(original);
    reduced.remove(CedarPermission.VALUE_CONSTRAINT_CREATE.getPermissionName());
    reduced.remove(CedarPermission.VALUE_CONSTRAINT_READ.getPermissionName());
    try {
      users.replaceRolesAndPermissions(id, fixture.getRoles(), reduced);
      Assertions.assertFalse(users.findUser(id).has(CedarPermission.VALUE_CONSTRAINT_READ));
      Assertions.assertEquals(200, send("/artifact-validations/value-constraint",
          MINIMAL_DEFINITION, ownerAuth, YAML, JSON).statusCode());
      Assertions.assertEquals(200, send("/artifact-conversions", MINIMAL_DEFINITION, ownerAuth, YAML, JSON).statusCode());
      READS.clear();
      assertRefused(send("/artifact-validations/field", BOUND_FIELD.formatted(publishedId, "1.2.2"),
          ownerAuth, YAML, JSON), 403, "dependency-unavailable");
      Assertions.assertTrue(READS.isEmpty());
    } finally {
      users.replaceRolesAndPermissions(id, fixture.getRoles(), original);
    }
  }
}
