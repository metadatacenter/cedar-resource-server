package org.metadatacenter.cedar.resource.deletion;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.cedar.resource.ScratchNeo4j;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A deletion is recorded before its artifact is deleted, so a process that stops between the two leaves
 * a recorded deletion for the server's relay to finish. The relay sends the deletion again, conditional
 * on the ETag the request had read, and the artifact server's answer decides what follows. A deletion, or
 * an artifact that is already gone, finishes in the graph. An artifact edited since then abandons the
 * deletion, and so do instances that reference a template, which the artifact server also answers with
 * 412. A refusal parks it for a person, and an outage leaves it to be tried again. The graph node goes
 * only in the first two cases, and only an outage is asked again.
 */
@Tag("integration")
class ArtifactDeletionCompletionServiceTest {

  private static final String LABEL = "CedarArtifactDeletionOutbox";

  private static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  /** The status the artifact server answers a deletion of each artifact with, by the artifact's UUID. */
  private static final Map<String, Integer> ANSWERS = new ConcurrentHashMap<>();
  /** The body the artifact server answers a deletion of an artifact with, where it gives one. */
  private static final Map<String, String> BODIES = new ConcurrentHashMap<>();
  /** The If-Match of every deletion the artifact server received, by the artifact's UUID. */
  private static final Map<String, List<String>> DELETIONS = new ConcurrentHashMap<>();
  /** Live content-store documents for concurrent HTTP DELETE tests (UUID -> ETag). */
  private static final Map<String, String> LIVE_DOCUMENTS = new ConcurrentHashMap<>();
  private static final Map<String, Runnable> BEFORE_GET_REPLY = new ConcurrentHashMap<>();
  private static HttpServer artifactServer;
  private static CedarConfig config;
  private static FolderServiceSession folders;
  private static CedarFolderId home;
  private static Driver driver;
  private static Neo4jArtifactDeletionOutbox outbox;

  @BeforeAll
  static void start() throws Exception {
    artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    artifactServer.createContext("/", ArtifactDeletionCompletionServiceTest::handleArtifact);
    artifactServer.start();
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0", "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1", "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
        "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifactServer.getAddress().getPort()),
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1", "CEDAR_OPENSEARCH_REST_PORT", "1"));
    config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    SERVER.before();
    TestAuthUtil.installInMemoryUserService(config);
    EmbeddedCedarNeo4j.seed(config);
    folders = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config)));
    home = folders.findHomeFolderOf().getResourceId();
    // Only the outbox lives in the scratch graph. The running server's scheduled relay cannot
    // see a partly prepared batch or change its counters while this test reads them.
    ScratchNeo4j.blank();
    driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
    outbox = new Neo4jArtifactDeletionOutbox(driver, 0);
  }

  @AfterAll
  static void stop() {
    SERVER.after();
    if (outbox != null) {
      outbox.close();
    }
    if (artifactServer != null) {
      artifactServer.stop(0);
    }
  }

  @Test
  void theArtifactServersAnswerDecidesWhetherARecordedDeletionFinishesStopsOrWaits() throws Exception {
    ch.qos.logback.classic.Logger relayLog = (ch.qos.logback.classic.Logger)
        org.slf4j.LoggerFactory.getLogger(ArtifactDeletionCompletionService.class);
    var logged = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    String deleted = recordedDeletion("Deleted when the relay asks", 204);
    String alreadyGone = recordedDeletion("Already gone when the relay asks", 404);
    String editedSince = recordedDeletion("Edited since its deletion was recorded", 412);
    String usedByInstances = recordedDeletion("Used by instances when the relay asks", 412,
        "{\"errorKey\":\"templateNotDeleted\",\"errorReasonKey\":\"templateReferencedInInstances\"}");
    String refused = recordedDeletion("Refused by the artifact server", 400);
    String failed = recordedDeletion("Failed inside the artifact server", 500);
    String unavailable = recordedDeletion("Asked while the artifact server is away", 503);
    assertEquals(7L, outbox.count());
    var index = new NoOpNodeIndexingService(config) {
      @Override
      public long removeDocumentFromIndex(CedarFilesystemResourceId resourceId) {
        throw new IllegalStateException("the index is unavailable");
      }
    };
    var relay = new ArtifactDeletionCompletionService(config, TestAuthUtil.getInMemoryUserService(config), index, outbox);
    logged.start();
    relayLog.addAppender(logged);
    try {
      // A failed projection and a failed DELETE each consume exactly one attempt per pass.
      List<String> pending = List.of(deleted, alreadyGone, failed, unavailable);
      relay.resumeSafely();
      for (String id : pending) {
        assertEquals(1L, attempts(id), "first pass over " + id);
      }
      try (Session session = driver.session()) {
        session.run("MATCH (e:" + LABEL + ") SET e.nextAttemptAt = 0").consume();
      }
      relay.resumeSafely();
      for (String id : pending) {
        assertEquals(2L, attempts(id), "second pass over " + id);
      }
    } finally {
      relayLog.detachAppender(logged);
      logged.stop();
    }
    for (String id : List.of(deleted, alreadyGone, editedSince, usedByInstances, refused, failed, unavailable)) {
      assertTrue(DELETIONS.containsKey(uuidOf(id)), "the relay never asked to delete " + id);
      for (String condition : DELETIONS.get(uuidOf(id))) {
        assertEquals(etagFor(ANSWERS.get(uuidOf(id))), condition, "a deletion was sent without the recorded ETag");
      }
    }
    for (String id : List.of(deleted, alreadyGone, editedSince, usedByInstances, refused)) {
      assertEquals(1, DELETIONS.get(uuidOf(id)).size(), "an answered deletion was asked again: " + id);
    }

    for (String id : List.of(deleted, alreadyGone)) {
      assertNull(folders.findArtifactById(CedarTemplateId.build(id)), "the graph node outlived its artifact");
      Map<String, Object> job = job(id);
      assertNotNull(job, "a failed index removal should be retried");
      assertEquals(Boolean.TRUE, job.get("artifactDeleted"), job.toString());
      assertEquals(Boolean.TRUE, job.get("graphDeleted"), job.toString());
    }

    assertNotNull(folders.findArtifactById(CedarTemplateId.build(editedSince)), "an edited artifact lost its node");
    assertNull(job(editedSince), "a deletion overtaken by an edit was kept");
    assertNotNull(folders.findArtifactById(CedarTemplateId.build(usedByInstances)), "a template instances use lost its node");
    assertNull(job(usedByInstances), "a deletion instances block was kept");
    // The two 412s end the deletion alike, and the log says which of them it was.
    List<String> abandoned = logged.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
        .filter(message -> message.startsWith("Abandoning deletion")).toList();
    assertTrue(abandoned.stream().anyMatch(message -> message.contains(usedByInstances)
        && message.contains("instances reference the template")), abandoned.toString());
    assertTrue(abandoned.stream().anyMatch(message -> message.contains(editedSince)
        && message.contains("the artifact advanced")), abandoned.toString());

    assertNotNull(folders.findArtifactById(CedarTemplateId.build(refused)), "a refused artifact lost its node");
    Map<String, Object> parked = job(refused);
    assertNotNull(parked, "a refused deletion was dropped rather than kept for a person");
    assertEquals(Boolean.TRUE, parked.get("parked"), parked.toString());
    assertTrue(String.valueOf(parked.get("parkedReason")).contains("400"), parked.toString());

    // A 500 says the artifact server failed, not that it refused, so the deletion waits like one it was away for.
    assertNotNull(folders.findArtifactById(CedarTemplateId.build(failed)), "a failure cost the artifact its node");
    Map<String, Object> retried = job(failed);
    assertNotEquals(Boolean.TRUE, retried.get("parked"), retried.toString());
    assertNotEquals(Boolean.TRUE, retried.get("artifactDeleted"), retried.toString());
    for (String id : List.of(failed, unavailable)) {
      assertEquals(2, DELETIONS.get(uuidOf(id)).size(), "the relay should retry the failed DELETE once");
    }

    assertNotNull(folders.findArtifactById(CedarTemplateId.build(unavailable)), "an outage cost the artifact its node");
    Map<String, Object> waiting = job(unavailable);
    assertNotEquals(Boolean.TRUE, waiting.get("parked"), waiting.toString());
    assertNotEquals(Boolean.TRUE, waiting.get("artifactDeleted"), waiting.toString());
  }

  @Test
  void twentyConcurrentDeletesYieldOneWinnerAndNineteen404s() throws Exception {
    // Case 1: With a healthy index, exactly one caller gets 204 and all 19 losers get 404 (zero 202s).
    var healthyCompletion = new ArtifactDeletionCompletionService(
        config, TestAuthUtil.getInMemoryUserService(config), new NoOpNodeIndexingService(config));
    org.metadatacenter.cedar.resource.resources.AbstractResourceServerResource
        .injectArtifactDeletionCompletionService(healthyCompletion);
    try {
      assertLateDeleteLeavesNoJob(healthyCompletion);
      runTwentyWayDeleteRace("Concurrent delete healthy index", 204);
      assertEquals(0L, healthyCompletion.getPendingCount(), "no deletion outbox entries remain");
    } finally {
      healthyCompletion.close();
    }

    // Case 2: Even when OpenSearch is unreachable (port 1), only the single winner receives 202
    // for pending index cleanup while all 19 losing callers still receive 404.
    var failingIndex = new NoOpNodeIndexingService(config) {
      @Override
      public long removeDocumentFromIndex(CedarFilesystemResourceId resourceId) {
        throw new IllegalStateException("the index is unavailable");
      }
    };
    var unavailableIndexCompletion = new ArtifactDeletionCompletionService(
        config, TestAuthUtil.getInMemoryUserService(config), failingIndex);
    org.metadatacenter.cedar.resource.resources.AbstractResourceServerResource
        .injectArtifactDeletionCompletionService(unavailableIndexCompletion);
    try {
      runTwentyWayDeleteRace("Concurrent delete unavailable index", 202);
      assertEquals(1L, unavailableIndexCompletion.getPendingCount(), "the winner still owns the pending cleanup");
    } finally {
      unavailableIndexCompletion.close();
      org.metadatacenter.cedar.resource.resources.AbstractResourceServerResource
          .injectArtifactDeletionCompletionService(null);
    }
  }

  private static String createDraft(String name) throws Exception {
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName(name);
    template.setVersion("1.0.0");
    template.setPublicationStatus("bibo:draft");
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    template.setLatestPublishedVersion(false);
    FolderServerArtifact created = folders.createResourceAsChildOfId(template, home);
    assertNotNull(created);
    return created.getId();
  }

  private static void assertLateDeleteLeavesNoJob(ArtifactDeletionCompletionService completion) throws Exception {
    String resourceId = createDraft("Deletion completed while GET was in flight");
    String uuid = uuidOf(resourceId);
    LIVE_DOCUMENTS.put(uuid, "\"1\"");
    // The losing request has read the graph and the artifact. Let the winner finish before
    // the loser receives its ETag, so the loser cannot rely on either earlier read.
    BEFORE_GET_REPLY.put(uuid, () -> {
      LIVE_DOCUMENTS.remove(uuid);
      assertTrue(folders.deleteResourceById(CedarTemplateId.build(resourceId)));
    });
    try {
      String encoded = java.net.URLEncoder.encode(resourceId, StandardCharsets.UTF_8);
      var uri = java.net.URI.create("http://127.0.0.1:" + SERVER.getLocalPort() + "/templates/" + encoded);
      var request = java.net.http.HttpRequest.newBuilder(uri).DELETE()
          .header("Authorization", "apiKey " + TestAuthUtil.getTestUser1(config).getFirstActiveApiKey())
          .header("If-Match", "\"1\"").build();
      var response = java.net.http.HttpClient.newHttpClient().send(request,
          java.net.http.HttpResponse.BodyHandlers.discarding());
      assertEquals(404, response.statusCode());
      assertFalse(BEFORE_GET_REPLY.containsKey(uuid));
      assertNull(folders.findArtifactById(CedarTemplateId.build(resourceId)));
      assertEquals(0L, completion.getPendingCount(), "a late request must not recreate a completed job");
    } finally {
      LIVE_DOCUMENTS.remove(uuid);
      BEFORE_GET_REPLY.remove(uuid);
    }
  }

  private static void runTwentyWayDeleteRace(String name, int expectedWinnerStatus) throws Exception {
    String resourceId = createDraft(name);
    LIVE_DOCUMENTS.put(uuidOf(resourceId), "\"1\"");

    int callers = 20;
    var client = java.net.http.HttpClient.newHttpClient();
    String encoded = java.net.URLEncoder.encode(resourceId, StandardCharsets.UTF_8);
    var uri = java.net.URI.create("http://127.0.0.1:" + SERVER.getLocalPort() + "/templates/" + encoded);
    String auth = "apiKey " + TestAuthUtil.getTestUser1(config).getFirstActiveApiKey();
    var ready = new java.util.concurrent.CountDownLatch(callers);
    var go = new java.util.concurrent.CountDownLatch(1);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(callers);
    try {
      List<java.util.concurrent.Future<Integer>> futures = new java.util.ArrayList<>();
      for (int i = 0; i < callers; i++) {
        futures.add(pool.submit(() -> {
          ready.countDown();
          go.await(10, java.util.concurrent.TimeUnit.SECONDS);
          var request = java.net.http.HttpRequest.newBuilder(uri)
              .DELETE()
              .header("Authorization", auth)
              .header("If-Match", "\"1\"")
              .build();
          return client.send(request, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
        }));
      }
      assertTrue(ready.await(10, java.util.concurrent.TimeUnit.SECONDS));
      go.countDown();
      int winners = 0, count404 = 0;
      List<Integer> statuses = new java.util.ArrayList<>();
      for (var future : futures) {
        int code = future.get(30, java.util.concurrent.TimeUnit.SECONDS);
        statuses.add(code);
        if (code == expectedWinnerStatus) winners++;
        else if (code == 404) count404++;
      }
      assertEquals(1, winners, "exactly one caller wins the concurrent DELETE (" + expectedWinnerStatus + "): " + statuses);
      assertEquals(callers - 1, count404, "all losing callers receive 404: " + statuses);
      assertNull(folders.findArtifactById(CedarTemplateId.build(resourceId)));
    } finally {
      pool.shutdownNow();
      LIVE_DOCUMENTS.remove(uuidOf(resourceId));
    }
  }

  /**
   * A draft template in the test user's home folder, with a deletion recorded for it as a request records
   * one before it deletes the artifact.
   */
  private static String recordedDeletion(String name, int answer) throws Exception {
    return recordedDeletion(name, answer, null);
  }

  private static String recordedDeletion(String name, int answer, String body) throws Exception {
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName(name);
    template.setVersion("1.0.0");
    template.setPublicationStatus("bibo:draft");
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    template.setLatestPublishedVersion(false);
    FolderServerArtifact created = folders.createResourceAsChildOfId(template, home);
    assertNotNull(created);
    ANSWERS.put(uuidOf(created.getId()), answer);
    if (body != null) {
      BODIES.put(uuidOf(created.getId()), body);
    }
    outbox.prepare(created.getId(), CedarResourceType.TEMPLATE, etagFor(answer),
        JsonMapper.STRICT_MAPPER.writeValueAsString(created), null, false);
    return created.getId();
  }

  /** The last segment of an identifier, which is all of it that an artifact server address may carry. */
  private static String uuidOf(String id) {
    return id.substring(id.lastIndexOf('/') + 1);
  }

  private static String etagFor(int answer) {
    return "\"read-before-" + answer + "\"";
  }

  private static Map<String, Object> job(String resourceId) {
    try (Session session = driver.session()) {
      var result = session.run("MATCH (e:" + LABEL + " {resourceId: $id}) RETURN properties(e) AS job",
          Map.of("id", resourceId));
      return result.hasNext() ? result.next().get("job").asMap() : null;
    }
  }

  private static long attempts(String resourceId) {
    Map<String, Object> job = job(resourceId);
    return job == null || job.get("attempts") == null ? 0 : ((Number) job.get("attempts")).longValue();
  }

  private static void handleArtifact(HttpExchange exchange) throws IOException {
    exchange.getRequestBody().readAllBytes();
    String path = exchange.getRequestURI().getRawPath();
    String id = uuidOf(URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1), StandardCharsets.UTF_8));
    if (LIVE_DOCUMENTS.containsKey(id) || "GET".equals(exchange.getRequestMethod())) {
      if ("GET".equals(exchange.getRequestMethod())) {
        String etag = LIVE_DOCUMENTS.get(id);
        Runnable beforeReply = BEFORE_GET_REPLY.remove(id);
        if (beforeReply != null) {
          beforeReply.run();
        }
        if (etag == null) {
          exchange.sendResponseHeaders(404, -1);
        } else {
          byte[] bytes = ("{\"@id\":\"" + id + "\"}").getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.getResponseHeaders().set("ETag", etag);
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
        }
        exchange.close();
        return;
      }
      if ("DELETE".equals(exchange.getRequestMethod()) && !ANSWERS.containsKey(id)) {
        String removed = LIVE_DOCUMENTS.remove(id);
        exchange.sendResponseHeaders(removed != null ? 204 : 404, -1);
        exchange.close();
        return;
      }
    }
    Integer answer = ANSWERS.get(id);
    if (!"DELETE".equals(exchange.getRequestMethod()) || answer == null) {
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
      return;
    }
    DELETIONS.computeIfAbsent(id, key -> new CopyOnWriteArrayList<>())
        .add(exchange.getRequestHeaders().getFirst("If-Match"));
    String body = BODIES.get(id);
    if (body == null) {
      exchange.sendResponseHeaders(answer, -1);
    } else {
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(answer, bytes.length);
      exchange.getResponseBody().write(bytes);
    }
    exchange.close();
  }
}
