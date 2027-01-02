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
import org.metadatacenter.artifacts.model.core.TemplateSchemaArtifact;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarResourceAddress;
import org.metadatacenter.id.CedarUntypedSchemaArtifactId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerElement;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.neo4j.Neo4jDrivers;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration tests for {@code PATCH /{schema-collection}/{id}/version}:
 * happy paths (with and without published predecessor, up and down above predecessor, across all
 * four schema artifact kinds), refusals (published, non-head draft, version <= predecessor,
 * invalid version, ETag mismatch / concurrent edit, missing If-Match, unauthorized non-owner),
 * rollback on graph update failure (document pre-image restored conditionally, no search projection),
 * and preservation of ordinary PUT and verbatim PUT lifecycle immutability.
 */
@Tag("integration")
class RenumberDraftTest {

  private record StoredDoc(ObjectNode body, long revision) {
    String etag() {
      return "\"" + revision + "\"";
    }
  }

  private record IndexedEvent(String resourceId, String version) {
  }

  private record PutRecord(String path, String query, String ifMatch, String version) {
  }

  private static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class,
          ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static final Map<String, StoredDoc> DOCUMENTS = new ConcurrentHashMap<>();
  private static final List<IndexedEvent> INDEXED = new CopyOnWriteArrayList<>();
  private static final List<PutRecord> PUT_HISTORY = new CopyOnWriteArrayList<>();

  private static volatile Consumer<String> onPutStored;
  private static volatile boolean simulateConcurrentPutConflict;

  private static HttpServer artifactServer;
  private static CedarConfig config;
  private static FolderServiceSession ownerFolders;
  private static CedarFolderId ownerHome;
  private static String ownerAuth;
  private static String otherUserAuth;
  private static Driver neo4jDriver;

  @BeforeAll
  static void setUp() throws Exception {
    artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    artifactServer.createContext("/", RenumberDraftTest::handleArtifact);
    artifactServer.start();

    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0",
        "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1",
        "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
        "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifactServer.getAddress().getPort()),
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1",
        "CEDAR_OPENSEARCH_REST_PORT", "1"));

    SERVER.before();
    config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(config);
    EmbeddedCedarNeo4j.seed(config);
    ownerAuth = TestAuthUtil.getTestUser1AuthHeader(config);
    otherUserAuth = TestAuthUtil.getTestUser2AuthHeader(config);

    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(config) {
          @Override
          public void indexDocument(FileSystemResource resource, CedarRequestContext requestContext) {
            String version = resource instanceof FolderServerSchemaArtifact schema && schema.getVersion() != null
                ? schema.getVersion().getValue() : null;
            INDEXED.add(new IndexedEvent(resource.getId(), version));
          }
        },
        new IndexUtils(config).getNodeSearchingService(),
        ClassScopedSearchPermissionServices.open(config));

    ownerFolders = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config)));
    ownerHome = ownerFolders.findHomeFolderOf().getResourceId();
    neo4jDriver = Neo4jDrivers.open(config);
  }

  @AfterAll
  static void tearDown() {
    if (neo4jDriver != null) neo4jDriver.close();
    SERVER.after();
    if (artifactServer != null) artifactServer.stop(0);
  }

  @BeforeEach
  void resetHooks() {
    INDEXED.clear();
    PUT_HISTORY.clear();
    onPutStored = null;
    simulateConcurrentPutConflict = false;
  }

  private static void handleArtifact(HttpExchange exchange) throws IOException {
    String method = exchange.getRequestMethod();
    String rawPath = exchange.getRequestURI().getRawPath();
    String query = exchange.getRequestURI().getRawQuery();
    String id = resolveIdFromPath(rawPath);

    if ("GET".equals(method)) {
      StoredDoc doc = DOCUMENTS.get(id);
      if (doc == null) {
        sendJson(exchange, 404, null, "{\"errorKey\":\"artifactNotFound\"}");
        return;
      }
      sendJson(exchange, 200, doc.etag(), doc.body().toString());
      return;
    }

    if ("PUT".equals(method)) {
      String bodyStr = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      String ifMatch = exchange.getRequestHeaders().getFirst("If-Match");
      StoredDoc existing = DOCUMENTS.get(id);
      if (existing == null) {
        sendJson(exchange, 404, null, "{\"errorKey\":\"artifactNotFound\"}");
        return;
      }
      if (simulateConcurrentPutConflict) {
        simulateConcurrentPutConflict = false;
        StoredDoc bumped = new StoredDoc(existing.body().deepCopy(), existing.revision() + 1);
        DOCUMENTS.put(id, bumped);
        sendJson(exchange, 412, null,
            "{\"errorKey\":\"artifactHasMovedOn\",\"parameters\":{\"currentETag\":" + bumped.etag() + "}}");
        return;
      }
      if (ifMatch == null || !ifMatch.equals(existing.etag())) {
        sendJson(exchange, 412, null,
            "{\"errorKey\":\"artifactHasMovedOn\",\"parameters\":{\"currentETag\":" + existing.etag() + "}}");
        return;
      }
      ObjectNode incoming = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(bodyStr);
      incoming.put("pav:lastUpdatedOn", "2026-12-30T12:00:00Z");
      incoming.put("oslc:modifiedBy", TestAuthUtil.getTestUser1(config).getId());
      StoredDoc next = new StoredDoc(incoming, existing.revision() + 1);
      DOCUMENTS.put(id, next);
      PUT_HISTORY.add(new PutRecord(rawPath, query, ifMatch, incoming.path("pav:version").asText()));
      Consumer<String> hook = onPutStored;
      if (hook != null) {
        onPutStored = null;
        hook.accept(id);
      }
      sendJson(exchange, 200, next.etag(), next.body().toString());
      return;
    }

    sendJson(exchange, 405, null, "{}");
  }

  private static String resolveIdFromPath(String rawPath) {
    String trimmed = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
    int slash = trimmed.indexOf('/');
    if (slash < 0) return trimmed;
    String collection = trimmed.substring(0, slash);
    String tail = trimmed.substring(slash + 1);
    int sub = tail.indexOf('/');
    String encodedId = sub >= 0 ? tail.substring(0, sub) : tail;
    String decoded = URLDecoder.decode(encodedId, StandardCharsets.UTF_8);
    if (decoded.startsWith("http://") || decoded.startsWith("https://")) {
      return decoded;
    }
    CedarResourceType type = switch (collection) {
      case "templates" -> CedarResourceType.TEMPLATE;
      case "template-elements" -> CedarResourceType.ELEMENT;
      case "template-fields" -> CedarResourceType.FIELD;
      case "value-constraints" -> CedarResourceType.VALUE_CONSTRAINT;
      default -> CedarResourceType.TEMPLATE;
    };
    return config.getLinkedDataUtil().resolveResourceId(type, decoded);
  }

  private static void sendJson(HttpExchange exchange, int status, String etag, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    if (etag != null) {
      exchange.getResponseHeaders().set("ETag", etag);
    }
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private static String createSchemaArtifact(CedarResourceType type, String version, String status,
                                             String previousId, boolean latestVersion,
                                             boolean latestDraft, boolean latestPublished) throws Exception {
    String id = config.getLinkedDataUtil().buildNewLinkedDataId(type);
    ObjectNode doc = switch (type) {
      case TEMPLATE -> new JsonArtifactRenderer().renderTemplateSchemaArtifact(
          TemplateSchemaArtifact.builder().withName("Template " + id).withJsonLdId(URI.create(id)).build());
      case ELEMENT -> {
        ObjectNode node = JsonMapper.STRICT_MAPPER.createObjectNode();
        node.put("@id", id);
        node.put("@type", "https://schema.metadatacenter.org/core/TemplateElement");
        node.put("schema:name", "Element " + id);
        node.put("schema:description", "desc");
        yield node;
      }
      case FIELD -> {
        ObjectNode node = JsonMapper.STRICT_MAPPER.createObjectNode();
        node.put("@id", id);
        node.put("@type", "https://schema.metadatacenter.org/core/TemplateField");
        node.put("schema:name", "Field " + id);
        node.put("schema:description", "desc");
        yield node;
      }
      case VALUE_CONSTRAINT -> {
        ObjectNode node = JsonMapper.STRICT_MAPPER.createObjectNode();
        node.put("@id", id);
        node.put("@type", "https://schema.metadatacenter.org/core/ValueConstraint");
        node.put("schema:name", "VC " + id);
        node.put("schema:description", "desc");
        yield node;
      }
      default -> throw new IllegalArgumentException("Unsupported type: " + type);
    };
    doc.put("pav:version", version);
    doc.put("bibo:status", status);
    if (previousId != null) {
      doc.put("pav:previousVersion", previousId);
    } else {
      doc.remove("pav:previousVersion");
    }
    DOCUMENTS.put(id, new StoredDoc(doc, 1));

    FolderServerSchemaArtifact node = switch (type) {
      case TEMPLATE -> new FolderServerTemplate();
      case ELEMENT -> new FolderServerElement();
      case FIELD -> new FolderServerField();
      case VALUE_CONSTRAINT -> new FolderServerValueConstraint();
      default -> throw new IllegalArgumentException("Unsupported type: " + type);
    };
    node.setId(id);
    node.setName(type.getValue() + " " + id);
    node.setDescription("desc");
    node.setVersion(version);
    node.setPublicationStatus(status);
    node.setLatestVersion(latestVersion);
    node.setLatestDraftVersion(latestDraft);
    node.setLatestPublishedVersion(latestPublished);
    if (previousId != null) {
      node.setPreviousVersion(CedarUntypedSchemaArtifactId.build(previousId));
    }
    assertNotNull(ownerFolders.createResourceAsChildOfId(node, ownerHome));
    // Clear the registration projection that createResourceAsChildOfId enqueues for fixture setup
    // so tests measure only projections queued by the renumber command itself.
    try (Session session = neo4jDriver.session()) {
      session.run("MATCH (j:CedarVersionProjection {resourceId:$id}) DELETE j", Map.of("id", id)).consume();
    }
    return id;
  }

  private static HttpResponse<String> patchVersion(String id, String body, String ifMatch, String auth) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder(
            URI.create("http://localhost:" + SERVER.getLocalPort() + "/" + CedarResourceAddress.selector(id) + "/version"))
        .timeout(Duration.ofSeconds(15))
        .header("Content-Type", "application/json")
        .method("PATCH", HttpRequest.BodyPublishers.ofString(body));
    if (auth != null) builder.header("Authorization", auth);
    if (ifMatch != null) builder.header("If-Match", ifMatch);
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> putArtifact(String id, String body, String ifMatch, boolean verbatim) throws Exception {
    String suffix = verbatim ? "?verbatim=true" : "";
    HttpRequest request = HttpRequest.newBuilder(
            URI.create("http://localhost:" + SERVER.getLocalPort() + "/" + CedarResourceAddress.selector(id) + suffix))
        .timeout(Duration.ofSeconds(15))
        .header("Authorization", ownerAuth)
        .header("Content-Type", "application/json")
        .header("If-Match", ifMatch)
        .PUT(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static long pendingProjectionCount(String resourceId) {
    try (Session session = neo4jDriver.session()) {
      return session.run("MATCH (j:CedarVersionProjection {resourceId:$id}) RETURN count(j) AS n",
          Map.of("id", resourceId)).single().get("n").asLong();
    }
  }

  @Test
  void renumbersHeadDraftWithPublishedPredecessorAcrossAllSchemaTypes() throws Exception {
    for (CedarResourceType type : List.of(
        CedarResourceType.TEMPLATE, CedarResourceType.ELEMENT,
        CedarResourceType.FIELD, CedarResourceType.VALUE_CONSTRAINT)) {
      INDEXED.clear();
      PUT_HISTORY.clear();

      String publishedId = createSchemaArtifact(type, "1.0.0", "bibo:published", null, false, false, true);
      String draftId = createSchemaArtifact(type, "1.0.1", "bibo:draft", publishedId, true, true, false);
      INDEXED.clear();

      // Raise version: 1.0.1 -> 2.0.0
      HttpResponse<String> raised = patchVersion(draftId, "{\"newVersion\":\"2.0.0\"}", "\"1\"", ownerAuth);
      assertEquals(200, raised.statusCode(), type + ": " + raised.body());
      String etagAfterRaise = raised.headers().firstValue("ETag").orElse(null);
      assertEquals("\"2\"", etagAfterRaise);

      JsonNode respBody = JsonMapper.STRICT_MAPPER.readTree(raised.body());
      assertEquals("2.0.0", respBody.path("pav:version").asText());
      assertEquals("bibo:draft", respBody.path("bibo:status").asText());

      // Stored document updated
      assertEquals("2.0.0", DOCUMENTS.get(draftId).body().path("pav:version").asText());
      assertEquals("bibo:draft", DOCUMENTS.get(draftId).body().path("bibo:status").asText());
      assertEquals(publishedId, DOCUMENTS.get(draftId).body().path("pav:previousVersion").asText());
      if (type == CedarResourceType.VALUE_CONSTRAINT) {
        assertEquals("value_constraint_transition=renumber", PUT_HISTORY.get(0).query());
      }

      // Neo4j graph node updated
      FolderServerSchemaArtifact graphNode = ownerFolders.findSchemaArtifactById(CedarUntypedSchemaArtifactId.build(draftId));
      assertNotNull(graphNode);
      assertEquals("2.0.0", graphNode.getVersion().getValue());
      assertEquals("bibo:draft", graphNode.getPublicationStatus().getValue());
      assertTrue(Boolean.TRUE.equals(graphNode.isLatestVersion()));
      assertTrue(Boolean.TRUE.equals(graphNode.isLatestDraftVersion()));

      // Search projection queued and completed with new version
      assertTrue(INDEXED.stream().anyMatch(e -> draftId.equals(e.resourceId()) && "2.0.0".equals(e.version())),
          "Expected search projection for " + type + " at 2.0.0, got: " + INDEXED);

      // Lower version while staying strictly above published predecessor 1.0.0: 2.0.0 -> 1.1.0
      INDEXED.clear();
      HttpResponse<String> lowered = patchVersion(draftId, "{\"newVersion\":\"1.1.0\"}", etagAfterRaise, ownerAuth);
      assertEquals(200, lowered.statusCode(), type + ": " + lowered.body());
      assertEquals("\"3\"", lowered.headers().firstValue("ETag").orElse(null));
      assertEquals("1.1.0", DOCUMENTS.get(draftId).body().path("pav:version").asText());
      assertEquals("1.1.0", ownerFolders.findSchemaArtifactById(CedarUntypedSchemaArtifactId.build(draftId)).getVersion().getValue());
      assertTrue(INDEXED.stream().anyMatch(e -> draftId.equals(e.resourceId()) && "1.1.0".equals(e.version())));
    }
  }

  @Test
  void renumbersInitialDraftWithoutPredecessorToAnyValidSemanticVersion() throws Exception {
    String draftId = createSchemaArtifact(CedarResourceType.TEMPLATE, "0.0.1", "bibo:draft", null, true, true, false);
    INDEXED.clear();

    HttpResponse<String> raised = patchVersion(draftId, "{\"newVersion\":\"1.0.0\"}", "\"1\"", ownerAuth);
    assertEquals(200, raised.statusCode(), raised.body());
    assertEquals("1.0.0", DOCUMENTS.get(draftId).body().path("pav:version").asText());
    assertEquals("1.0.0", ownerFolders.findSchemaArtifactById(CedarUntypedSchemaArtifactId.build(draftId)).getVersion().getValue());
    assertTrue(INDEXED.stream().anyMatch(e -> draftId.equals(e.resourceId()) && "1.0.0".equals(e.version())));

    // Initial draft can also move back down to 0.0.1
    HttpResponse<String> lowered = patchVersion(draftId, "{\"newVersion\":\"0.0.1\"}", "\"2\"", ownerAuth);
    assertEquals(200, lowered.statusCode(), lowered.body());
    assertEquals("0.0.1", DOCUMENTS.get(draftId).body().path("pav:version").asText());
    assertEquals("0.0.1", ownerFolders.findSchemaArtifactById(CedarUntypedSchemaArtifactId.build(draftId)).getVersion().getValue());
  }

  @Test
  void refusesPublishedArtifactAndNonHeadDraft() throws Exception {
    String publishedId = createSchemaArtifact(CedarResourceType.TEMPLATE, "1.0.0", "bibo:published", null, true, false, true);
    INDEXED.clear();

    HttpResponse<String> publishedRefusal = patchVersion(publishedId, "{\"newVersion\":\"2.0.0\"}", "\"1\"", ownerAuth);
    assertEquals(400, publishedRefusal.statusCode(), publishedRefusal.body());
    assertEquals("publishedArtifactCanNotBeChanged",
        JsonMapper.STRICT_MAPPER.readTree(publishedRefusal.body()).path("errorKey").asText());
    assertEquals("1.0.0", DOCUMENTS.get(publishedId).body().path("pav:version").asText());
    assertTrue(INDEXED.isEmpty());

    // Non-head draft (a draft that has a successor)
    String nonHeadDraftId = createSchemaArtifact(CedarResourceType.TEMPLATE, "1.0.0", "bibo:draft", null, false, false, false);
    createSchemaArtifact(CedarResourceType.TEMPLATE, "1.0.1", "bibo:draft", nonHeadDraftId, true, true, false);
    INDEXED.clear();

    HttpResponse<String> nonHeadRefusal = patchVersion(nonHeadDraftId, "{\"newVersion\":\"1.0.5\"}", "\"1\"", ownerAuth);
    assertEquals(409, nonHeadRefusal.statusCode(), nonHeadRefusal.body());
    assertEquals("versioningOnlyOnLatest",
        JsonMapper.STRICT_MAPPER.readTree(nonHeadRefusal.body()).path("errorKey").asText());
    assertEquals("1.0.0", DOCUMENTS.get(nonHeadDraftId).body().path("pav:version").asText());
    assertTrue(INDEXED.isEmpty());
  }

  @Test
  void refusesVersionEqualToOrLowerThanPredecessorAndInvalidVersions() throws Exception {
    String publishedId = createSchemaArtifact(CedarResourceType.TEMPLATE, "1.0.0", "bibo:published", null, false, false, true);
    String draftId = createSchemaArtifact(CedarResourceType.TEMPLATE, "1.0.1", "bibo:draft", publishedId, true, true, false);
    INDEXED.clear();

    // Equal to predecessor
    HttpResponse<String> equal = patchVersion(draftId, "{\"newVersion\":\"1.0.0\"}", "\"1\"", ownerAuth);
    assertEquals(400, equal.statusCode(), equal.body());
    JsonNode equalBody = JsonMapper.STRICT_MAPPER.readTree(equal.body());
    assertEquals("invalidData", equalBody.path("errorKey").asText());
    assertEquals("versionNotAbovePredecessor", equalBody.path("errorReasonKey").asText());

    // Lower than predecessor
    HttpResponse<String> lower = patchVersion(draftId, "{\"newVersion\":\"0.9.9\"}", "\"1\"", ownerAuth);
    assertEquals(400, lower.statusCode(), lower.body());
    assertEquals("versionNotAbovePredecessor",
        JsonMapper.STRICT_MAPPER.readTree(lower.body()).path("errorReasonKey").asText());

    // Invalid version strings
    for (String bad : List.of("0.0.0", "1.0", "abc", "", "01.0.0")) {
      HttpResponse<String> invalid = patchVersion(draftId, "{\"newVersion\":\"" + bad + "\"}", "\"1\"", ownerAuth);
      assertEquals(400, invalid.statusCode(), bad + ": " + invalid.body());
      assertEquals("invalidData", JsonMapper.STRICT_MAPPER.readTree(invalid.body()).path("errorKey").asText());
    }

    // Extra field refused
    HttpResponse<String> extra = patchVersion(draftId, "{\"newVersion\":\"2.0.0\",\"extra\":true}", "\"1\"", ownerAuth);
    assertEquals(400, extra.statusCode(), extra.body());

    // Nothing changed
    assertEquals("1.0.1", DOCUMENTS.get(draftId).body().path("pav:version").asText());
    assertEquals("1.0.1", ownerFolders.findSchemaArtifactById(CedarUntypedSchemaArtifactId.build(draftId)).getVersion().getValue());
    assertTrue(INDEXED.isEmpty());
  }

  @Test
  void refusesMissingIfMatchAndConcurrentModificationWithoutMutatingGraphOrQueueingSearch() throws Exception {
    String publishedId = createSchemaArtifact(CedarResourceType.TEMPLATE, "1.0.0", "bibo:published", null, false, false, true);
    String draftId = createSchemaArtifact(CedarResourceType.TEMPLATE, "1.0.1", "bibo:draft", publishedId, true, true, false);
    INDEXED.clear();

    // Missing If-Match -> 428
    HttpResponse<String> missing = patchVersion(draftId, "{\"newVersion\":\"2.0.0\"}", null, ownerAuth);
    assertEquals(428, missing.statusCode(), missing.body());
    assertEquals("artifactPreconditionRequired",
        JsonMapper.STRICT_MAPPER.readTree(missing.body()).path("errorKey").asText());

    // Stale If-Match caught on read -> 412
    HttpResponse<String> stale = patchVersion(draftId, "{\"newVersion\":\"2.0.0\"}", "\"99\"", ownerAuth);
    assertEquals(412, stale.statusCode(), stale.body());
    assertEquals("artifactHasMovedOn", JsonMapper.STRICT_MAPPER.readTree(stale.body()).path("errorKey").asText());

    // Concurrent edit between read and conditional PUT -> artifact server answers 412
    simulateConcurrentPutConflict = true;
    HttpResponse<String> race = patchVersion(draftId, "{\"newVersion\":\"2.0.0\"}", "\"1\"", ownerAuth);
    assertEquals(412, race.statusCode(), race.body());
    assertEquals("artifactHasMovedOn", JsonMapper.STRICT_MAPPER.readTree(race.body()).path("errorKey").asText());

    // Neither Neo4j nor search was touched
    assertEquals("1.0.1", ownerFolders.findSchemaArtifactById(CedarUntypedSchemaArtifactId.build(draftId)).getVersion().getValue());
    assertEquals(0, pendingProjectionCount(draftId));
    assertTrue(INDEXED.isEmpty());
  }

  @Test
  void refusesUnauthorizedAndNonOwnerCallersEvenWithManagerGrant() throws Exception {
    String draftId = createSchemaArtifact(CedarResourceType.TEMPLATE, "0.0.1", "bibo:draft", null, true, true, false);
    // Grant test user 2 MANAGER role (highest non-owner role)
    CedarRequestContext ownerCtx = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config));
    var permSession = CedarDataServices.getInstance().getResourcePermissionServiceSession(ownerCtx);
    var req = new ResourcePermissionsRequest();
    var user = new ResourcePermissionUser();
    user.setId(TestAuthUtil.getTestUser2(config).getId());
    req.setUserPermissions(List.of(new ResourcePermissionUserPermissionPair(user, ResourceRole.MANAGER)));
    permSession.updateResourcePermissions(CedarUntypedSchemaArtifactId.build(draftId), req);
    INDEXED.clear();

    // Unauthenticated -> 401
    HttpResponse<String> unauth = patchVersion(draftId, "{\"newVersion\":\"1.0.0\"}", "\"1\"", null);
    assertEquals(401, unauth.statusCode(), unauth.body());

    // Non-owner Manager -> 403 versioningOnlyByOwner
    HttpResponse<String> nonOwner = patchVersion(draftId, "{\"newVersion\":\"1.0.0\"}", "\"1\"", otherUserAuth);
    assertEquals(403, nonOwner.statusCode(), nonOwner.body());
    assertEquals("versioningOnlyByOwner",
        JsonMapper.STRICT_MAPPER.readTree(nonOwner.body()).path("errorKey").asText());

    assertEquals("0.0.1", DOCUMENTS.get(draftId).body().path("pav:version").asText());
    assertEquals("0.0.1", ownerFolders.findSchemaArtifactById(CedarUntypedSchemaArtifactId.build(draftId)).getVersion().getValue());
    assertTrue(INDEXED.isEmpty());
  }

  @Test
  void restoresDocumentPreImageAndQueuesNoProjectionWhenGraphUpdateFails() throws Exception {
    for (CedarResourceType type : List.of(CedarResourceType.TEMPLATE, CedarResourceType.VALUE_CONSTRAINT)) {
      INDEXED.clear();
      PUT_HISTORY.clear();

      String publishedId = createSchemaArtifact(type, "1.0.0", "bibo:published", null, false, false, true);
      String draftId = createSchemaArtifact(type, "1.0.1", "bibo:draft", publishedId, true, true, false);
      INDEXED.clear();

      // Simulate a concurrent publication in Neo4j landing right after the document PUT succeeds,
      // causing VersionChainTransaction.requireRenumberDraft to throw VersionTransitionConflictException under the lock!
      onPutStored = id -> {
        try (Session session = neo4jDriver.session()) {
          session.run("MATCH (a:Artifact {_id:$id}) SET a.bibo_status='bibo:published'", Map.of("id", id)).consume();
        }
      };

      HttpResponse<String> failed = patchVersion(draftId, "{\"newVersion\":\"2.0.0\"}", "\"1\"", ownerAuth);
      assertEquals(409, failed.statusCode(), type + ": " + failed.body());
      assertEquals("versioningOnlyOnLatest",
          JsonMapper.STRICT_MAPPER.readTree(failed.body()).path("errorKey").asText());

      // Artifact store received the forward PUT (2.0.0) AND the compensating restore PUT back to pre-image (1.0.1)
      // conditional on the replacement ETag ("2")!
      assertEquals(2, PUT_HISTORY.size(), type + " puts: " + PUT_HISTORY);
      assertEquals("2.0.0", PUT_HISTORY.get(0).version());
      assertEquals("\"1\"", PUT_HISTORY.get(0).ifMatch());
      assertEquals("1.0.1", PUT_HISTORY.get(1).version());
      assertEquals("\"2\"", PUT_HISTORY.get(1).ifMatch());
      if (type == CedarResourceType.VALUE_CONSTRAINT) {
        assertEquals("value_constraint_transition=renumber", PUT_HISTORY.get(1).query());
      } else {
        assertTrue(PUT_HISTORY.get(1).query() != null && PUT_HISTORY.get(1).query().contains("restore_bindings=true"));
      }

      // Final stored document holds the restored pre-image version 1.0.1
      assertEquals("1.0.1", DOCUMENTS.get(draftId).body().path("pav:version").asText());
      // Graph node version remained 1.0.1, and NO search projection was queued!
      assertEquals("1.0.1", ownerFolders.findSchemaArtifactById(CedarUntypedSchemaArtifactId.build(draftId)).getVersion().getValue());
      assertEquals(0, pendingProjectionCount(draftId));
      assertTrue(INDEXED.isEmpty(), "Failed graph update must not queue search projection: " + INDEXED);
    }
  }

  @Test
  void ordinaryUpdateAndVerbatimWriteStillRefuseVersionMutations() throws Exception {
    String draftId = createSchemaArtifact(CedarResourceType.TEMPLATE, "0.0.1", "bibo:draft", null, true, true, false);
    ObjectNode mutated = DOCUMENTS.get(draftId).body().deepCopy();
    mutated.put("pav:version", "1.0.0");

    // Ordinary PUT refuses pav:version change
    HttpResponse<String> ordinary = putArtifact(draftId, mutated.toString(), "\"1\"", false);
    assertEquals(400, ordinary.statusCode(), ordinary.body());
    assertEquals("invalidData", JsonMapper.STRICT_MAPPER.readTree(ordinary.body()).path("errorKey").asText());

    // Verbatim PUT refuses pav:version change (needs admin / WRITE_ARTIFACT_VERBATIM, check with admin user)
    String adminAuth = TestAuthUtil.getAdminUserAuthHeader(config);
    HttpRequest verbatimReq = HttpRequest.newBuilder(
            URI.create("http://localhost:" + SERVER.getLocalPort() + "/"
                + CedarResourceAddress.selector(draftId) + "?verbatim=true"))
        .timeout(Duration.ofSeconds(15))
        .header("Authorization", adminAuth)
        .header("Content-Type", "application/json")
        .header("If-Match", "\"1\"")
        .PUT(HttpRequest.BodyPublishers.ofString(mutated.toString()))
        .build();
    HttpResponse<String> verbatim = CLIENT.send(verbatimReq, HttpResponse.BodyHandlers.ofString());
    assertEquals(400, verbatim.statusCode(), verbatim.body());
    assertEquals("verbatimWriteRefused", JsonMapper.STRICT_MAPPER.readTree(verbatim.body()).path("errorKey").asText());

    // Stored document and graph remain untouched at 0.0.1
    assertEquals("0.0.1", DOCUMENTS.get(draftId).body().path("pav:version").asText());
    assertEquals("0.0.1", ownerFolders.findSchemaArtifactById(CedarUntypedSchemaArtifactId.build(draftId)).getVersion().getValue());
  }
}
