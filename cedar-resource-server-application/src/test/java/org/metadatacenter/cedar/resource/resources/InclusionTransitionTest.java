package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.*;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** Real resource HTTP and graph, with conditional document-store responses and ordered competing writes. */
@Tag("integration")
class InclusionTransitionTest {
  private record Stored(ObjectNode body, long revision) { String etag() { return "\"" + revision + "\""; } }
  private static final Map<String, Stored> documents = new ConcurrentHashMap<>();
  private static HttpServer artifactServer;
  private static ExecutorService artifactThreads;
  private static CedarConfig config;
  private static FolderServiceSession folders;
  private static CedarFolderId home;
  private static String authorization;
  private static volatile String mode, sourceId, targetId;
  private static final java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
  private static final HttpClient client = HttpClient.newHttpClient();
  private static final DropwizardTestSupport<ResourceServerConfiguration> server =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
  @BeforeAll
  static void start() throws Exception {
    artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    artifactThreads = Executors.newCachedThreadPool();
    artifactServer.setExecutor(artifactThreads);
    artifactServer.createContext("/", InclusionTransitionTest::handleArtifact);
    artifactServer.start();
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0", "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1", "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
        "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifactServer.getAddress().getPort()),
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1", "CEDAR_OPENSEARCH_REST_PORT", "1"));
    server.before();
    config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(config);
    EmbeddedCedarNeo4j.seed(config);
    authorization = TestAuthUtil.getTestUser1AuthHeader(config);
    folders = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config)));
    home = folders.findHomeFolderOf().getResourceId();
    AbstractResourceServerResource.injectServices(new NoOpNodeIndexingService(config),
        new IndexUtils(config).getNodeSearchingService(), ClassScopedSearchPermissionServices.open(config));
  }

  @AfterAll
  static void stop() {
    server.after();
    artifactServer.stop(0);
    artifactThreads.shutdownNow();
  }


  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"published", "edited", "instance", "counted", "normal",
      "removed"})
  void propagationRespectsChangesAfterItsGraphPreflight(String change) throws Exception {
    mode = change;
    writes.set(0);
    sourceId = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.ELEMENT);
    targetId = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    var oldElement = org.metadatacenter.artifacts.model.core.ElementSchemaArtifact.builder()
        .withName("Included element").withJsonLdId(URI.create(sourceId))
        .withPropertyUri(URI.create("https://schema.metadatacenter.org/properties/included-element")).build();
    var newElement = org.metadatacenter.artifacts.model.core.ElementSchemaArtifact.builder()
        .withName("Included element").withJsonLdId(URI.create(sourceId))
        .withPropertyUri(URI.create("https://schema.metadatacenter.org/properties/included-element"))
        .withFieldSchema(org.metadatacenter.artifacts.model.core.TextField.builder().withName("New field")
            .withPropertyUri(URI.create("https://schema.metadatacenter.org/properties/new-field")).build()).build();
    var renderer = new org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer();
    var target = renderer.renderTemplateSchemaArtifact(org.metadatacenter.artifacts.model.core.TemplateSchemaArtifact.builder()
        .withName("Target").withJsonLdId(URI.create(targetId)).withElementSchema(oldElement).build());
    documents.put(sourceId, new Stored(renderer.renderElementSchemaArtifact(newElement), 1));
    documents.put(targetId, new Stored(target, 1));
    var elementNode = new org.metadatacenter.model.folderserver.basic.FolderServerElement();
    elementNode.setId(sourceId); elementNode.setName("Source " + sourceId);
    elementNode.setVersion("0.0.1"); elementNode.setPublicationStatus("bibo:draft");
    assertNotNull(folders.createResourceAsChildOfId(elementNode, home));
    var targetNode = new FolderServerTemplate();
    targetNode.setId(targetId); targetNode.setName("Target " + targetId);
    targetNode.setVersion("0.0.1"); targetNode.setPublicationStatus("bibo:draft");
    assertNotNull(folders.createResourceAsChildOfId(targetNode, home));
    assertTrue(CedarDataServices.getInstance().getInclusionSubgraphServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config)))
        .updateInclusionArcs(targetNode.getResourceId(), java.util.List.of(sourceId)));
    String body = "{\"@id\":\"" + sourceId + "\",\"templates\":{\"" + targetId + "\":{\"operation\":\"update\"}}}";
    var preview = post("/inclusion-subgraphs/query", body);
    assertEquals(200, preview.statusCode(), preview.body());
    if (change.equals("counted")) {
      // An instance the graph already holds, so the resource server's own count refuses the change
      // before any write, rather than leaving the refusal to the artifact server.
      var instance = new org.metadatacenter.model.folderserver.basic.FolderServerInstance();
      instance.setId(config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE));
      instance.setName("Instance of " + targetId);
      instance.setIsBasedOn(org.metadatacenter.id.CedarTemplateId.build(targetId));
      assertNotNull(folders.createResourceAsChildOfId(instance, home));
    }
    long restoresPending = AbstractResourceServerResource.artifactRestoreCompletionService.getPendingCount();
    var result = post("/command/update-inclusion-subgraph", body);
    if (change.equals("removed")) {
      // The target's node left the graph once its document was written, so the graph could not record the
      // write. The document is put back on the write's ETag, and nothing is left for the relay.
      assertEquals(500, result.statusCode(), result.body());
      assertEquals(2, writes.get(), "the propagated write was not put back");
      assertEquals(target, documents.get(targetId).body(), "the target's document still holds the propagation");
      assertEquals(restoresPending, AbstractResourceServerResource.artifactRestoreCompletionService.getPendingCount(),
          "a put-back the request made was left for the relay");
    } else if (change.equals("counted")) {
      assertEquals(400, result.statusCode(), result.body());
      var refusal = JsonMapper.STRICT_MAPPER.readTree(result.body());
      assertEquals("invalidData", refusal.path("errorKey").asText(), result.body());
      assertEquals(targetId, refusal.path("parameters").path("templateId").asText(), result.body());
      assertEquals(1, refusal.path("parameters").path("numberOfInstances").asLong(), result.body());
      assertEquals(0, writes.get(), "a template with instances must not be written");
      assertFalse(documents.get(targetId).body().toString().contains("New field"));
    } else if (change.equals("normal")) {
      assertEquals(200, result.statusCode(), result.body());
      assertEquals(1, writes.get());
      assertTrue(documents.get(targetId).body().toString().contains("New field"));
      // The graph write records the target's projection as due, and the request writes it out at once.
      var neo = org.metadatacenter.server.neo4j.Neo4jConfig.fromCedarConfig(config);
      try (var driver = org.neo4j.driver.GraphDatabase.driver(neo.getUri(),
          org.neo4j.driver.AuthTokens.basic(neo.getUserName(), neo.getUserPassword())); var session = driver.session()) {
        assertEquals(0, session.run("MATCH (j:CedarVersionProjection {resourceId:$id}) RETURN count(j) AS n",
            Map.of("id", targetId)).single().get("n").asInt(), "the propagated target's projection was left pending");
      }
    } else {
      assertTrue(result.statusCode() >= 400, result.body());
      if (!change.equals("published")) assertRefusedWrite(result);
      if (change.equals("instance")) {
        var answer = JsonMapper.STRICT_MAPPER.readTree(result.body()).path("objects").path("report").path("outcomes")
            .path(0).path("artifactServerAnswer");
        assertEquals("templateReferencedInInstances", answer.path("errorReasonKey").asText(),
            "the artifact server's reason for refusing the write did not reach the caller: " + result.body());
      }
      assertEquals(0, writes.get(), "a later publish, edit or first instance must not be overwritten");
      assertFalse(documents.get(targetId).body().toString().contains("New field"));
      if (change.equals("edited")) assertEquals("Concurrent edit", documents.get(targetId).body().path("schema:name").asText());
      if (change.equals("published")) assertEquals("bibo:published", documents.get(targetId).body().path("bibo:status").asText());
    }
  }

  /**
   * A write the artifact server refused answers 502 in the shared error body. The update report is in
   * objects.report, and it names the target, its failure and the artifact server's status.
   */
  private static void assertRefusedWrite(HttpResponse<String> result) throws IOException {
    assertEquals(502, result.statusCode(), result.body());
    assertTrue(result.headers().firstValue("Content-Type").orElse("").startsWith("application/json"),
        result.headers().toString());
    var body = JsonMapper.STRICT_MAPPER.readTree(result.body());
    assertEquals(502, body.path("statusCode").asInt(), result.body());
    assertEquals("BAD_GATEWAY", body.path("status").asText(), result.body());
    assertEquals("upstreamServerError", body.path("errorKey").asText(), result.body());
    assertEquals("The artifact server refused 1 of 1 propagation writes. The report lists what became of each "
        + "target.", body.path("message").asText(), result.body());
    var report = body.path("objects").path("report");
    assertFalse(report.path("complete").asBoolean(true), result.body());
    assertEquals(sourceId, report.path("tree").path("@id").asText(), result.body());
    assertEquals(1, report.path("outcomes").size(), result.body());
    var outcome = report.path("outcomes").path(0);
    assertEquals("FAILED", outcome.path("status").asText(), result.body());
    assertEquals(sourceId, outcome.path("sourceId").asText(), result.body());
    assertEquals(targetId, outcome.path("targetId").asText(), result.body());
    assertEquals(412, outcome.path("artifactServerStatus").asInt(), result.body());
  }

  private static HttpResponse<String> post(String path, String body) throws Exception {
    return client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + server.getLocalPort() + path))
        .timeout(Duration.ofSeconds(20)).header("Authorization", authorization).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void handleArtifact(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    String id = config.getLinkedDataUtil().resolveResourceId(
        CedarResourceType.forPrefix(path.split("/")[1]), path.substring(path.indexOf('/', 1) + 1).replaceFirst("/inclusion$", ""));
    Stored stored = documents.get(id);
    if (stored == null) { respond(exchange, 404, null); return; }
    if (exchange.getRequestMethod().equals("GET")) {
      // Publication commits its document after the graph admission check, before the target read.
      if (id.equals(sourceId) && mode.equals("published")) {
        Stored before = documents.get(targetId);
        documents.put(targetId, new Stored(before.body().deepCopy().put("bibo:status", "bibo:published"), before.revision() + 1));
      }
      if (id.equals(targetId) && mode.equals("edited")) {
        documents.put(targetId, new Stored(stored.body().deepCopy().put("schema:name", "Concurrent edit"), stored.revision() + 1));
      }
      respond(exchange, 200, stored);
      return;
    }
    if (exchange.getRequestMethod().equals("PUT")) {
      // A first instance is committed after the resource server's count, before the content write.
      // The protected artifact endpoint must enforce this condition at the storage boundary.
      if (mode.equals("instance") && path.endsWith("/inclusion")) {
        refuse(exchange, 412, "{\"errorKey\":\"templateNotUpdated\",\"errorReasonKey\":\"templateReferencedInInstances\","
            + "\"message\":\"Instances use this template\"}");
        return;
      }
      if (!stored.etag().equals(exchange.getRequestHeaders().getFirst("If-Match"))) { respond(exchange, 412, null); return; }
      ObjectNode body = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(exchange.getRequestBody());
      Stored replacement = new Stored(body, stored.revision() + 1);
      if (!documents.replace(id, stored, replacement)) { respond(exchange, 412, null); return; }
      if (writes.incrementAndGet() == 1 && mode.equals("removed") && id.equals(targetId)) {
        assertTrue(folders.deleteResourceById(org.metadatacenter.id.CedarTemplateId.build(targetId)));
      }
      respond(exchange, 200, replacement);
      return;
    }
    respond(exchange, 405, null);
  }
  private static void refuse(HttpExchange exchange, int status, String body) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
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
