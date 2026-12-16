package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Recursive folder deletion of trees that hold standalone value constraints, through the real resource
 * HTTP API and graph, with a recording document store.
 *
 * <p>No service can yet prove, for a whole tree and before deletion begins, that no saved artifact pins a
 * value-constraint revision, including artifacts the caller cannot read. Until one can, a tree that holds
 * a value constraint must be refused as a whole: nothing in it may be deleted, whatever the constraint's
 * status and whether or not definition writes are enabled.
 */
@Tag("integration")
class RecursiveValueConstraintDeletionTest {
  private record Stored(ObjectNode body, long revision) { String etag() { return "\"" + revision + "\""; } }
  private static final Map<String, Stored> documents = new ConcurrentHashMap<>();
  private static final List<String> deleteRequests = new CopyOnWriteArrayList<>();
  private static volatile String unavailableId;
  private static HttpServer artifactServer;
  private static ExecutorService artifactThreads;
  private static CedarConfig config;
  private static org.neo4j.driver.Driver graph;
  private static FolderServiceSession folders;
  private static CedarFolderId home;
  private static String authorization;
  private static org.metadatacenter.cedar.resource.deletion.ArtifactDeletionCompletionService completion;
  private static final HttpClient client = HttpClient.newHttpClient();
  private static final DropwizardTestSupport<ResourceServerConfiguration> server =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  static void start() throws Exception {
    artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    artifactThreads = Executors.newCachedThreadPool();
    artifactServer.setExecutor(artifactThreads);
    artifactServer.createContext("/", RecursiveValueConstraintDeletionTest::handleArtifact);
    artifactServer.start();
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0", "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1", "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
        "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifactServer.getAddress().getPort()),
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1", "CEDAR_OPENSEARCH_REST_PORT", "1"));
    server.before();
    config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    var neo = org.metadatacenter.server.neo4j.Neo4jConfig.fromCedarConfig(config);
    graph = org.neo4j.driver.GraphDatabase.driver(neo.getUri(),
        org.neo4j.driver.AuthTokens.basic(neo.getUserName(), neo.getUserPassword()));
    TestAuthUtil.installInMemoryUserService(config);
    EmbeddedCedarNeo4j.seed(config);
    authorization = TestAuthUtil.getTestUser1AuthHeader(config);
    folders = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config)));
    home = folders.findHomeFolderOf().getResourceId();
    completion = new org.metadatacenter.cedar.resource.deletion.ArtifactDeletionCompletionService(config,
        CedarDataServices.getInstance().getNeoUserService(), new NoOpNodeIndexingService(config));
    AbstractResourceServerResource.injectArtifactDeletionCompletionService(completion);
    AbstractResourceServerResource.injectServices(new NoOpNodeIndexingService(config),
        new IndexUtils(config).getNodeSearchingService(), ClassScopedSearchPermissionServices.open(config));
  }

  @AfterAll
  static void stop() {
    definitionWrites(false);
    graph.close();
    completion.close();
    server.after();
    artifactServer.stop(0);
    artifactThreads.shutdownNow();
  }

  @BeforeEach
  void reset() {
    documents.clear();
    deleteRequests.clear();
    unavailableId = null;
  }

  @AfterEach
  void restoreTheDeploymentSwitch() {
    definitionWrites(false);
  }

  /** The embedded server shares one configuration for the life of the fork; restore it after each test. */
  private static void definitionWrites(boolean enabled) {
    try {
      JsonMapper.MAPPER.updateValue(config.getValueConstraintFeatures(), Map.of("definitionWrites", enabled));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * A value constraint deep in the tree blocks the whole tree. The inventory recognizes it under its own
   * type and reports it as the one item that cannot be deleted, and the confirmation deletes nothing:
   * not the instance that would go first, nor any graph node, document or outbox job.
   */
  @ParameterizedTest(name = "status {0}, definition writes {1}")
  @CsvSource({"bibo:draft,true", "bibo:draft,false", "bibo:published,true", "bibo:published,false"})
  void aValueConstraintRefusesTheWholeTreeBeforeAnythingIsDeleted(String status, boolean writes) throws Exception {
    definitionWrites(writes);
    var root = folder("Mixed root ", home);
    var sub = folder("Mixed sub ", root);
    var deeper = folder("Mixed deeper ", sub);
    String template = template(root);
    String instance = instance(template, sub);
    String constraint = valueConstraint(deeper, status);

    JsonNode plan = plan(root);
    assertFalse(plan.path("allowed").asBoolean(), plan.toString());
    assertEquals(1, plan.path("counts").path("value-constraint").asInt(), plan.toString());
    assertEquals(3, plan.path("counts").path("folder").asInt(), plan.toString());
    assertEquals(1, plan.path("restrictedItems").asInt(), plan.toString());
    assertEquals(0, plan.path("protectedFolders").asInt(), plan.toString());
    assertEquals(0, plan.path("templatesWithOutsideInstances").asInt(), plan.toString());
    JsonNode item = itemOfType(plan, "value-constraint");
    assertEquals(constraint, item.path("id").asText(), "an authorized value constraint is identified");
    assertFalse(item.path("deletable").asBoolean(), plan.toString());
    for (JsonNode other : plan.path("items")) {
      if (!other.path("type").asText().equals("value-constraint")) {
        assertTrue(other.path("deletable").asBoolean(), "only the value constraint blocks: " + other);
      }
    }

    var reply = call(root, plan.path("token").asText());
    assertEquals(409, reply.statusCode(), reply.body());
    var body = JsonMapper.STRICT_MAPPER.readTree(reply.body());
    assertEquals("folderCanNotBeDeleted", body.path("errorKey").asText(), reply.body());
    var outcome = body.path("objects").path("outcome");
    assertEquals("blocked", outcome.path("status").asText(), reply.body());
    assertEquals("FOLDER_DELETE_BLOCKED", outcome.path("code").asText(), reply.body());
    outcome.path("deleted").forEach(n -> assertEquals(0, n.asInt(), reply.body()));

    assertNothingDeleted(List.of(root, sub, deeper), List.of(template, instance, constraint));
  }

  /**
   * A confirmation issued before a value constraint arrived is stale. A fresh inventory then blocks.
   * Once the value constraint has moved out of the tree, the rest of the tree is deleted and the value
   * constraint is left untouched.
   */
  @Test
  void aValueConstraintThatArrivesAfterConfirmationIsRefusedUntilItLeaves() throws Exception {
    definitionWrites(true);
    var root = folder("Arrival root ", home);
    var sub = folder("Arrival sub ", root);
    String template = template(root);
    String instance = instance(template, sub);
    JsonNode clean = plan(root);
    assertTrue(clean.path("allowed").asBoolean(), clean.toString());
    assertEquals(List.of("folder", "template", "element", "field", "instance"), fieldNames(clean.path("counts")),
        "a folder without value constraints keeps its counts");

    String constraint = valueConstraint(sub, "bibo:published");
    var stale = call(root, clean.path("token").asText());
    assertEquals(409, stale.statusCode(), stale.body());
    assertEquals("changed", JsonMapper.STRICT_MAPPER.readTree(stale.body())
        .path("objects").path("outcome").path("status").asText(), stale.body());
    JsonNode blocked = plan(root);
    assertFalse(blocked.path("allowed").asBoolean(), blocked.toString());
    assertEquals(409, call(root, blocked.path("token").asText()).statusCode());
    assertNothingDeleted(List.of(root, sub), List.of(template, instance, constraint));

    assertTrue(folders.moveResource(CedarValueConstraintId.build(constraint), home));
    JsonNode after = plan(root);
    assertTrue(after.path("allowed").asBoolean(), after.toString());
    var reply = call(root, after.path("token").asText());
    assertEquals(200, reply.statusCode(), reply.body());
    assertEquals("completed", JsonMapper.STRICT_MAPPER.readTree(reply.body()).path("status").asText(), reply.body());
    assertNull(folders.findFolderById(root));
    assertFalse(deleteRequests.contains(constraint), "a value constraint outside the tree is never deleted");
    assertTrue(documents.containsKey(constraint));
    assertNotNull(folders.findArtifactById(CedarValueConstraintId.build(constraint)));
  }

  /** A value constraint whose revision cannot be read makes the inventory incomplete, so it is refused. */
  @Test
  void aValueConstraintThatCannotBeReadMakesTheInventoryUnavailable() throws Exception {
    definitionWrites(true);
    var root = folder("Unreadable root ", home);
    String template = template(root);
    String constraint = valueConstraint(root, "bibo:draft");
    String token = plan(root).path("token").asText();
    unavailableId = constraint;
    for (var reply : List.of(call(root, null), call(root, token))) {
      assertEquals(409, reply.statusCode(), reply.body());
      var body = JsonMapper.STRICT_MAPPER.readTree(reply.body());
      assertEquals("The complete inventory could not be checked. Refresh and try again.",
          body.path("message").asText(), reply.body());
      assertTrue(body.path("objects").isEmpty(), reply.body());
      assertFalse(reply.body().contains(constraint), "a refusal does not identify the value constraint");
    }
    assertNothingDeleted(List.of(root), List.of(template, constraint));
  }

  // Fixtures

  private static void assertNothingDeleted(List<CedarFolderId> folderIds, List<String> artifactIds) {
    assertTrue(deleteRequests.isEmpty(), "the document store received deletions: " + deleteRequests);
    for (CedarFolderId id : folderIds) assertNotNull(folders.findFolderById(id), id.getId());
    for (String id : artifactIds) {
      assertTrue(documents.containsKey(id), id);
      assertNotNull(folders.findArtifactById(org.metadatacenter.id.CedarUntypedArtifactId.build(id)), id);
    }
    try (var session = graph.session()) {
      List<String> ids = new ArrayList<>(artifactIds);
      folderIds.forEach(f -> ids.add(f.getId()));
      long pending = session.run("MATCH (j:CedarArtifactDeletionOutbox) WHERE j.resourceId IN $ids RETURN count(j) AS n",
          Map.of("ids", ids)).single().get("n").asLong();
      assertEquals(0, pending, "a refused tree leaves no deletion job");
    }
  }

  private static JsonNode itemOfType(JsonNode plan, String type) {
    for (JsonNode item : plan.path("items")) if (item.path("type").asText().equals(type)) return item;
    throw new AssertionError("No " + type + " in " + plan);
  }

  private static List<String> fieldNames(JsonNode object) {
    List<String> names = new ArrayList<>();
    object.fieldNames().forEachRemaining(names::add);
    return names;
  }

  private static CedarFolderId folder(String name, CedarFolderId parent) {
    var node = new FolderServerFolder();
    node.setName(name + UUID.randomUUID());
    var id = CedarFolderId.build(config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FOLDER));
    return folders.createFolderAsChildOfId(node, parent, id).getResourceId();
  }

  private static String template(CedarFolderId parent) {
    String id = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    var node = new FolderServerTemplate();
    node.setId(id); node.setName(id); node.setVersion("0.0.1"); node.setPublicationStatus("bibo:draft");
    assertNotNull(folders.createResourceAsChildOfId(node, parent));
    documents.put(id, new Stored(JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id), 1));
    return id;
  }

  private static String instance(String template, CedarFolderId parent) {
    String id = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE);
    var node = new FolderServerInstance();
    node.setId(id); node.setName(id); node.setIsBasedOn(CedarTemplateId.build(template));
    assertNotNull(folders.createResourceAsChildOfId(node, parent));
    documents.put(id, new Stored(JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id)
        .put("schema:isBasedOn", template), 1));
    return id;
  }

  private static String valueConstraint(CedarFolderId parent, String status) {
    String id = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    var node = new FolderServerValueConstraint();
    node.setId(id); node.setName("Specimen identifier " + id); node.setVersion("0.0.1"); node.setPublicationStatus(status);
    assertNotNull(folders.createResourceAsChildOfId(node, parent));
    documents.put(id, new Stored(JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id)
        .put("bibo:status", status), 1));
    return id;
  }

  private static HttpResponse<String> call(CedarFolderId root, String token) throws Exception {
    var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + server.getLocalPort() + "/folders/"
            + URLEncoder.encode(root.getId(), StandardCharsets.UTF_8) + "/deletion"))
        .timeout(Duration.ofSeconds(25)).header("Authorization", authorization).header("Content-Type", "application/json");
    if (token == null) builder.GET();
    else builder.POST(HttpRequest.BodyPublishers.ofString("{\"token\":\"" + token + "\"}"));
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static JsonNode plan(CedarFolderId root) throws Exception {
    var reply = call(root, null);
    assertEquals(200, reply.statusCode(), reply.body());
    return JsonMapper.STRICT_MAPPER.readTree(reply.body());
  }

  private static void handleArtifact(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    if (path.equals("/templates/deletion-references")) {
      var references = JsonMapper.STRICT_MAPPER.createObjectNode();
      for (var template : JsonMapper.STRICT_MAPPER.readTree(exchange.getRequestBody())) {
        String templateId = config.getLinkedDataUtil().resolveResourceId(CedarResourceType.TEMPLATE, template.asText());
        var array = references.putArray(templateId);
        documents.forEach((id, value) -> {
          if (templateId.equals(value.body().path("schema:isBasedOn").asText())) array.add(id);
        });
      }
      respond(exchange, 200, new Stored(references, 1));
      return;
    }
    String id = config.getLinkedDataUtil().resolveResourceId(
        CedarResourceType.forPrefix(path.split("/")[1]), path.substring(path.indexOf('/', 1) + 1));
    if (exchange.getRequestMethod().equals("DELETE")) {
      // Record every attempt, including one the store would refuse, so a test can prove none was made.
      deleteRequests.add(id);
      Stored stored = documents.get(id);
      if (stored == null || !stored.etag().equals(exchange.getRequestHeaders().getFirst("If-Match"))) {
        respond(exchange, stored == null ? 404 : 412, null);
        return;
      }
      documents.remove(id);
      respond(exchange, 204, null);
      return;
    }
    if (id.equals(unavailableId)) { respond(exchange, 500, null); return; }
    Stored stored = documents.get(id);
    if (stored == null) { respond(exchange, 404, null); return; }
    if (exchange.getRequestMethod().equals("GET")) { respond(exchange, 200, stored); return; }
    respond(exchange, 405, null);
  }

  private static void respond(HttpExchange exchange, int status, Stored stored) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    if (stored != null) exchange.getResponseHeaders().set("ETag", stored.etag());
    byte[] bytes = (stored == null ? "{}" : stored.body().toString()).getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
    if (status != 204) exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
