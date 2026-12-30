package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.metadatacenter.artifacts.model.core.NumericField;
import org.metadatacenter.artifacts.model.core.NumericFieldInstance;
import org.metadatacenter.artifacts.model.core.TemplateInstanceArtifact;
import org.metadatacenter.artifacts.model.core.TemplateSchemaArtifact;
import org.metadatacenter.artifacts.model.core.TextField;
import org.metadatacenter.artifacts.model.core.TextFieldInstance;
import org.metadatacenter.artifacts.model.core.Version;
import org.metadatacenter.artifacts.model.core.fields.XsdNumericDatatype;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.deltafinder.TemplateUpdateComparison;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.validation.CedarValidator;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A draft template with instances keeps the schema those instances were validated against, unless the caller
 * overrides that. The update check says what a PUT would do, and both count the instances the caller cannot read.
 *
 * <p>The graph is embedded and the artifact server is a stub. The stub enforces the two rules the real one does
 * about instances: a write to the inclusion route needs a template with none, and so does any ordinary write that
 * adds, removes or replaces a child. Without them the override would appear to permit what it does not.
 */
@Tag("integration")
class TemplateUpdateGuardTest {

  private enum Dependent { READABLE, HIDDEN }

  private static final Map<String, ObjectNode> DOCUMENTS = new ConcurrentHashMap<>();
  private static final List<String> WRITES = new CopyOnWriteArrayList<>();
  private static final String ETAG = "\"1\"";
  private static final URI AGE = URI.create("https://schema.metadatacenter.org/properties/Age");
  private static final String HIDDEN_NAME = "Confidential participant";
  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static HttpServer artifactServer;
  private static CedarConfig config;
  private static CedarUser author;
  private static CedarUser colleague;

  /** The artifact store holds an instance that the graph does not, as while one is being created. */
  private static volatile boolean instanceBeingCreated;

  private String id;
  private ObjectNode stored;

  static {
    try {
      artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException("Could not bind the stub artifact server", e);
    }
    artifactServer.createContext("/", TemplateUpdateGuardTest::handleArtifact);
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

  private static final DropwizardTestSupport<ResourceServerConfiguration> SERVER = new DropwizardTestSupport<>(
      ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  static void start() throws Exception {
    SERVER.before();
    config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(config);
    EmbeddedCedarNeo4j.seed(config);
    author = TestAuthUtil.getTestUser1(config);
    colleague = TestAuthUtil.getTestUser2(config);
    AbstractResourceServerResource.injectServices(new NoOpNodeIndexingService(config),
        new IndexUtils(config).getNodeSearchingService(), ClassScopedSearchPermissionServices.open(config));
  }

  @AfterAll
  static void stop() {
    SERVER.after();
    artifactServer.stop(0);
  }

  @BeforeEach
  void storeATemplate() throws Exception {
    WRITES.clear();
    instanceBeingCreated = false;
    id = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    stored = template(text("Diagnosis"));
    DOCUMENTS.put(id, stored);
    FolderServerTemplate node = new FolderServerTemplate();
    node.setId(id);
    node.setName("Study");
    node.setDescription("");
    node.setVersion("0.0.1");
    node.setPublicationStatus("bibo:draft");
    node.setLatestVersion(true);
    node.setLatestDraftVersion(true);
    node.setLatestPublishedVersion(false);
    assertNotNull(folders(author).createResourceAsChildOfId(node, folders(author).findHomeFolderOf().getResourceId()));
  }

  // ---------------------------------------------------------------- the check

  @Test
  void theCheckCountsHiddenInstancesAndSaysNothingElseAboutThem() throws Exception {
    addInstance(Dependent.READABLE);
    String hidden = addInstance(Dependent.HIDDEN);

    HttpResponse<String> response = check(withNotes());

    assertEquals(200, response.statusCode(), response.body());
    JsonNode check = json(response);
    assertCounts(check, 1, 1);
    assertFalse(check.path("canBeUpdated").asBoolean(true), response.body());
    assertNothingLeaked(response, hidden);
  }

  @Test
  void aTemplateWithOnlyHiddenInstancesIsNotReportedAsUnused() throws Exception {
    String hidden = addInstance(Dependent.HIDDEN);

    HttpResponse<String> response = check(withNotes());

    JsonNode check = json(response);
    assertCounts(check, 0, 1);
    assertFalse(check.path("canBeUpdated").asBoolean(true), response.body());
    assertNothingLeaked(response, hidden);
  }

  @Test
  void aTemplateWithNoInstancesCanBeUpdated() throws Exception {
    JsonNode check = json(check(withNotes()));
    assertCounts(check, 0, 0);
    assertTrue(check.path("canBeUpdated").asBoolean(false), check.toString());
  }

  // ---------------------------------------------------------------- an older stored schema

  /**
   * Numeric fields once let an empty answer omit its datatype, and the current shape requires it. The described template
   * is the same, so before the stored schemas were compared the check called this save safe.
   */
  @ParameterizedTest
  @EnumSource(Dependent.class)
  void rewritingAnOlderSchemaIsImpactfulWhenAnInstanceWouldBecomeInvalid(Dependent dependent) throws Exception {
    ObjectNode current = stored.deepCopy();
    storeOlderShape();
    String instance = addInstance(dependent);
    DOCUMENTS.get(instance).putObject("Age").putNull("@value");
    assertTrue(valid(instance, stored), "the fixture must be valid under the stored schema");
    assertFalse(valid(instance, current), "the fixture must be invalid under the current shape");

    HttpResponse<String> response = check(current);

    JsonNode check = json(response);
    assertFalse(check.path("canBeUpdated").asBoolean(true), response.body());
    assertEquals(0, check.path("destructiveChanges").asInt(-1), response.body());
    assertEquals(0, check.path("nonDestructiveChanges").asInt(-1), response.body());
    assertTrue(check.path("storedSchemaChanges").asBoolean(), response.body());
    assertEquals(1, check.path("invalidatedInstances").asInt(-1), response.body());
    if (dependent == Dependent.HIDDEN) assertNothingLeaked(response, instance);
    assertRefused(put(current, ""), dependent == Dependent.READABLE ? 1 : 0, dependent == Dependent.HIDDEN ? 1 : 0);
  }

  /** Nearly every older template in use is rewritten by its next save, and its instances rarely notice. */
  @Test
  void rewritingAnOlderSchemaIsAllowedWhenEveryInstanceStaysValid() throws Exception {
    ObjectNode current = stored.deepCopy();
    storeOlderShape();
    addInstance(Dependent.READABLE);
    addInstance(Dependent.HIDDEN);

    JsonNode check = json(check(current));

    assertTrue(check.path("canBeUpdated").asBoolean(false), check.toString());
    assertTrue(check.path("storedSchemaChanges").asBoolean(false), check.toString());
    assertEquals(0, check.path("invalidatedInstances").asInt(-1), check.toString());
    assertEquals(0, check.path("unverifiedInstances").asInt(-1), check.toString());
    HttpResponse<String> saved = put(current, "");
    assertEquals(200, saved.statusCode(), saved.body());
  }

  @Test
  void anInstanceThatCannotBeReadIsNotAssumedToStayValid() throws Exception {
    ObjectNode current = stored.deepCopy();
    storeOlderShape();
    DOCUMENTS.remove(addInstance(Dependent.READABLE));

    JsonNode check = json(check(current));

    assertFalse(check.path("canBeUpdated").asBoolean(true), check.toString());
    assertEquals(1, check.path("unverifiedInstances").asInt(-1), check.toString());
  }

  /** Instances too many to validate in one request are reported as unverified, which is not permission to save. */
  @Test
  void moreInstancesThanOneRequestValidatesAreNotAssumedToStayValid() {
    long instances = TemplateUpdateImpact.MAX_VALIDATED_INSTANCES + 1L;
    ObjectNode current = stored.deepCopy();
    storeOlderShape();
    TemplateUpdateImpact impact = TemplateUpdateImpact.assess(new TemplateUpdateImpact.Dependents(instances, 0),
        new TemplateUpdateComparison(0, 0, true), stored, current, CedarTemplateId.build(id),
        new TemplateUpdateImpact.InstanceSource(config, null, null));
    assertFalse(impact.canBeUpdated());
    assertEquals(instances, impact.describe().get("unverifiedInstances"));
  }

  // ---------------------------------------------------------------- the direct PUT

  @ParameterizedTest
  @EnumSource(Dependent.class)
  void anAdditiveEditIsRefused(Dependent dependent) throws Exception {
    String instance = addInstance(dependent);
    HttpResponse<String> response = put(withNotes(), "");
    assertRefused(response, dependent == Dependent.READABLE ? 1 : 0, dependent == Dependent.HIDDEN ? 1 : 0);
    assertEquals(1, json(response).path("parameters").path("nonDestructiveChanges").asInt(), response.body());
    if (dependent == Dependent.HIDDEN) assertNothingLeaked(response, instance);
  }

  @ParameterizedTest
  @EnumSource(Dependent.class)
  void aBreakingEditIsRefused(Dependent dependent) throws Exception {
    String instance = addInstance(dependent);
    HttpResponse<String> response = put(required(), "");
    assertRefused(response, dependent == Dependent.READABLE ? 1 : 0, dependent == Dependent.HIDDEN ? 1 : 0);
    assertEquals(1, json(response).path("parameters").path("destructiveChanges").asInt(), response.body());
    if (dependent == Dependent.HIDDEN) assertNothingLeaked(response, instance);
  }

  @Test
  void anExplicitlyFalseOverrideIsNoOverride() throws Exception {
    addInstance(Dependent.READABLE);
    assertRefused(put(required(), "?allow_breaking_update=false"), 1, 0);
  }

  @Test
  void anEditOfATemplateWithNoInstancesIsSavedUnderTheFence() throws Exception {
    HttpResponse<String> response = put(withNotes(), "");
    assertEquals(200, response.statusCode(), response.body());
    assertEquals(1, WRITES.size());
    assertTrue(WRITES.get(0).endsWith("/inclusion"), WRITES.toString());
  }

  /** The graph shows no instance when the edit is judged, and the store has one when it is written. */
  @Test
  void anInstanceCreatedDuringTheRequestStillPreventsTheEdit() throws Exception {
    instanceBeingCreated = true;
    HttpResponse<String> response = put(required(), "");
    assertRefused(response, 0, 0);
  }

  @ParameterizedTest
  @EnumSource(Dependent.class)
  void anEditThatLeavesTheSchemaAloneIsSaved(Dependent dependent) throws Exception {
    addInstance(dependent);
    ObjectNode reworded = stored.deepCopy().put("schema:description", "Reworded");
    ((ObjectNode) reworded.at("/properties/Diagnosis")).put("schema:description", "What the clinician recorded");
    HttpResponse<String> response = put(reworded, "");
    assertEquals(200, response.statusCode(), response.body());
    assertEquals("Reworded", DOCUMENTS.get(id).path("schema:description").asText());
    assertEquals(200, put(DOCUMENTS.get(id).deepCopy(), "").statusCode(), "an identical document is no change");
  }

  @ParameterizedTest
  @EnumSource(Dependent.class)
  void theOverrideSavesAChangeToAnExistingField(Dependent dependent) throws Exception {
    addInstance(dependent);
    HttpResponse<String> response = put(required(), "?allow_breaking_update=true");
    assertEquals(200, response.statusCode(), response.body());
    assertTrue(DOCUMENTS.get(id).at("/properties/Diagnosis/_valueConstraints/requiredValue").asBoolean());
  }

  /** The artifact server refuses new, removed and replaced children of a template in use, whoever asks. */
  @Test
  void theOverrideCannotAddAChildToATemplateWithInstances() throws Exception {
    addInstance(Dependent.READABLE);
    HttpResponse<String> response = put(withNotes(), "?allow_breaking_update=true");
    assertRefused(response, 1, 0);
    assertTrue(json(response).path("message").asText().contains("allow_breaking_update does not permit it"),
        response.body());
  }

  /** An administrator's repair of a stored document has a permission of its own and is not judged as an edit. */
  @Test
  void aVerbatimRepairIsNotRefused() throws Exception {
    addInstance(Dependent.READABLE);
    HttpResponse<String> response = send(HttpRequest.newBuilder(request("/templates/", "?verbatim=true").build().uri())
        .header("Authorization", TestAuthUtil.getAdminUserAuthHeader(config)).header("Content-Type", "application/json")
        .header("If-Match", ETAG).PUT(HttpRequest.BodyPublishers.ofString(required().toString())));
    assertEquals(200, response.statusCode(), response.body());
  }

  @Test
  void aStalePreconditionIsStillAStalePrecondition() throws Exception {
    addInstance(Dependent.READABLE);
    HttpResponse<String> response = put(withNotes(), "", "\"0\"");
    assertEquals(412, response.statusCode(), response.body());
    assertEquals("artifactHasMovedOn", json(response).path("errorKey").asText(), response.body());
  }

  // ---------------------------------------------------------------- fixtures

  private static TextField.TextFieldBuilder text(String name) {
    return TextField.builder().withName(name)
        .withJsonLdId(URI.create("https://repo.metadatacenter.org/template-fields/" + name))
        .withPropertyUri(URI.create("https://schema.metadatacenter.org/properties/" + name));
  }

  private ObjectNode template(TextField.TextFieldBuilder... fields) {
    TemplateSchemaArtifact.Builder template = TemplateSchemaArtifact.builder().withName("Study")
        .withJsonLdId(URI.create(id)).withVersion(Version.fromString("0.0.1"));
    template.withFieldSchema(NumericField.builder().withName("Age").withNumericType(XsdNumericDatatype.INT)
        .withJsonLdId(URI.create("https://repo.metadatacenter.org/template-fields/Age")).withPropertyUri(AGE).build());
    for (TextField.TextFieldBuilder field : fields) template.withFieldSchema(field.build());
    return new JsonArtifactRenderer().renderTemplateSchemaArtifact(template.build());
  }

  private ObjectNode withNotes() {
    return template(text("Diagnosis"), text("Notes"));
  }

  private ObjectNode required() {
    return template(text("Diagnosis").withRequiredValue(true));
  }

  private void storeOlderShape() {
    ((ObjectNode) stored.at("/properties/Age")).putArray("required").add("@value");
  }

  private String addInstance(Dependent dependent) throws Exception {
    CedarUser owner = dependent == Dependent.READABLE ? author : colleague;
    String instanceId = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE);
    String name = dependent == Dependent.HIDDEN ? HIDDEN_NAME : "Participant";
    FolderServerInstance node = new FolderServerInstance();
    node.setId(instanceId);
    node.setName(name);
    node.setDescription("");
    node.setIsBasedOn(CedarTemplateId.build(id));
    assertNotNull(folders(owner).createResourceAsChildOfId(node, folders(owner).findHomeFolderOf().getResourceId()));
    DOCUMENTS.put(instanceId, new JsonArtifactRenderer().renderTemplateInstanceArtifact(
        TemplateInstanceArtifact.builder().withName(name).withJsonLdId(URI.create(instanceId))
            .withIsBasedOn(URI.create(id)).withCreatedBy(URI.create(owner.getId()))
            .withModifiedBy(URI.create(owner.getId())).withCreatedOn(OffsetDateTime.parse("2026-01-01T00:00:00Z"))
            .withLastUpdatedOn(OffsetDateTime.parse("2026-01-01T00:00:00Z"))
            .withJsonLdContextEntry("Diagnosis", URI.create("https://schema.metadatacenter.org/properties/Diagnosis"))
            .withSingleInstanceFieldInstance("Diagnosis", TextFieldInstance.builder().withValue("Flu").build())
            .withJsonLdContextEntry("Age", AGE)
            .withSingleInstanceFieldInstance("Age",
                NumericFieldInstance.builder().withType(XsdNumericDatatype.INT).withValue(30).build())
            .build()));
    assertTrue(valid(instanceId, stored), "an instance that was never valid cannot show whether it stays so");
    return instanceId;
  }

  private static boolean valid(String instanceId, JsonNode template) throws Exception {
    return new CedarValidator().validateTemplateInstance(DOCUMENTS.get(instanceId).deepCopy(), template.deepCopy())
        .canSave();
  }

  private static FolderServiceSession folders(CedarUser user) throws Exception {
    return CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(user));
  }

  // ---------------------------------------------------------------- assertions

  private static JsonNode json(HttpResponse<String> response) throws IOException {
    return JsonMapper.STRICT_MAPPER.readTree(response.body());
  }

  private static void assertCounts(JsonNode answer, long readable, long hidden) {
    assertEquals(readable + hidden, answer.path("numberOfInstances").asLong(-1), answer.toString());
    assertEquals(readable, answer.path("numberOfReadableInstances").asLong(-1), answer.toString());
    assertEquals(hidden, answer.path("numberOfHiddenInstances").asLong(-1), answer.toString());
  }

  private void assertRefused(HttpResponse<String> response, long readable, long hidden) throws IOException {
    assertEquals(409, response.statusCode(), response.body());
    JsonNode refusal = json(response);
    assertEquals("templateNotUpdated", refusal.path("errorKey").asText(), response.body());
    assertEquals("templateReferencedInInstances", refusal.path("errorReasonKey").asText(), response.body());
    assertCounts(refusal.path("parameters"), readable, hidden);
    assertTrue(WRITES.isEmpty(), "a refused update was written: " + WRITES);
    assertEquals(stored, DOCUMENTS.get(id), "a refused update changed the stored template");
  }

  private static void assertNothingLeaked(HttpResponse<String> response, String hiddenInstanceId) {
    assertFalse(response.body().contains(hiddenInstanceId.substring(hiddenInstanceId.lastIndexOf('/') + 1)),
        response.body());
    assertFalse(response.body().contains(HIDDEN_NAME), response.body());
  }

  // ---------------------------------------------------------------- transport

  private HttpResponse<String> check(ObjectNode proposed) throws Exception {
    return send(request("/template-update-checks/", "").POST(HttpRequest.BodyPublishers.ofString(proposed.toString())));
  }

  private HttpResponse<String> put(ObjectNode proposed, String query) throws Exception {
    return put(proposed, query, ETAG);
  }

  private HttpResponse<String> put(ObjectNode proposed, String query, String ifMatch) throws Exception {
    return send(request("/templates/", query).header("If-Match", ifMatch)
        .PUT(HttpRequest.BodyPublishers.ofString(proposed.toString())));
  }

  private HttpRequest.Builder request(String route, String query) {
    return HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + route
            + URLEncoder.encode(id, StandardCharsets.UTF_8) + query))
        .header("Authorization", TestAuthUtil.getTestUser1AuthHeader(config))
        .header("Content-Type", "application/json");
  }

  private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void handleArtifact(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    boolean fenced = path.endsWith("/inclusion");
    String[] parts = path.substring(1).replaceFirst("/inclusion$", "").split("/", 2);
    String artifact = config.getLinkedDataUtil().resolveResourceId(CedarResourceType.forPrefix(parts[0]),
        URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
    ObjectNode document = DOCUMENTS.get(artifact);
    if (document == null) {
      respond(exchange, 404, "{\"errorKey\":\"artifactNotFound\"}");
    } else if (exchange.getRequestMethod().equals("GET")) {
      respond(exchange, 200, document.toString());
    } else if (!ETAG.equals(exchange.getRequestHeaders().getFirst("If-Match"))) {
      respond(exchange, 412, "{\"errorKey\":\"artifactHasMovedOn\"}");
    } else {
      ObjectNode replacement = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(exchange.getRequestBody());
      if ((fenced || !children(document).equals(children(replacement))) && referenced(artifact)) {
        respond(exchange, 412, "{\"errorKey\":\"templateNotUpdated\","
            + "\"errorReasonKey\":\"templateReferencedInInstances\",\"message\":\"Instances reference the template\"}");
        return;
      }
      WRITES.add(path);
      DOCUMENTS.put(artifact, replacement);
      respond(exchange, 200, replacement.toString());
    }
  }

  private static boolean referenced(String templateId) {
    return instanceBeingCreated || DOCUMENTS.values().stream()
        .anyMatch(document -> templateId.equals(document.path("schema:isBasedOn").asText()));
  }

  private static Set<String> children(ObjectNode template) {
    Set<String> children = new TreeSet<>();
    template.path("properties").fields().forEachRemaining(property -> {
      if (property.getValue().path("@type").isTextual()) {
        children.add(property.getKey() + " " + property.getValue().path("@id").asText());
      }
    });
    return children;
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.getResponseHeaders().set("ETag", ETAG);
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
