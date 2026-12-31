package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.metadatacenter.model.folderserver.basic.FolderServerElement;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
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

/** Real resource HTTP and embedded graph, with a controllable content-store HTTP boundary. */
@Tag("integration")
class CrossStoreSequenceTest {
  private record Stored(ObjectNode body, long revision) { String etag() { return "\"" + revision + "\""; } }
  private static final Map<String, Stored> documents = new ConcurrentHashMap<>();
  private static HttpServer artifactServer;
  private static ExecutorService artifactThreads;
  private static CedarConfig config;
  private static FolderServiceSession folders;
  private static CedarFolderId home;
  private static String authorization;
  private static volatile String delayedName;
  private static volatile CountDownLatch firstWriteStored;
  private static volatile CountDownLatch releaseFirstReply;
  private static volatile Runnable afterPost;
  private static volatile String copiedId;
  private static volatile boolean refuseCleanup;
  private static volatile boolean compressedCreationValidator;
  /** The next create by PUT loses its answer and is held back until a case stores it. */
  private static volatile boolean holdingTheNextCreate;
  private static final Map<String, ObjectNode> heldCreates = new ConcurrentHashMap<>();
  private static final HttpClient client = HttpClient.newHttpClient();
  /**
   * The bound on every wait here: a request, a latch, the server's own call to the artifact server. Each guards
   * against a hang and none measures speed. A whole-estate build at a load average of 220 slowed a request here past
   * 20 seconds, so the bound is generous.
   */
  private static final Duration HANG_BOUND = Duration.ofMinutes(2);
  private static final DropwizardTestSupport<ResourceServerConfiguration> server =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  static void start() throws Exception {
    artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    artifactThreads = Executors.newCachedThreadPool();
    artifactServer.setExecutor(artifactThreads);
    artifactServer.createContext("/", CrossStoreSequenceTest::handleArtifact);
    artifactServer.start();
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0", "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1", "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
        "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifactServer.getAddress().getPort()),
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1", "CEDAR_OPENSEARCH_REST_PORT", "1",
        "CEDAR_HTTP_ARTIFACT_RESPONSE_MS", Long.toString(HANG_BOUND.toMillis())));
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

  @AfterEach
  void clearHooks() {
    if (releaseFirstReply != null) releaseFirstReply.countDown();
    delayedName = null;
    afterPost = null;
    refuseCleanup = false;
    compressedCreationValidator = false;
    holdingTheNextCreate = false;
  }

  @AfterAll
  static void stop() {
    server.after();
    artifactServer.stop(0);
    artifactThreads.shutdownNow();
  }

  @Test
  void aDelayedEarlierWriteCannotReplaceTheGraphOfALaterSuccessfulWrite() throws Exception {
    String id = createTemplate("Before overlapping writes");
    ObjectNode first = documents.get(id).body().deepCopy();
    first.put("schema:name", "First writer");
    ObjectNode second = first.deepCopy();
    second.put("schema:name", "Second writer");
    delayedName = "First writer";
    firstWriteStored = new CountDownLatch(1);
    releaseFirstReply = new CountDownLatch(1);
    CompletableFuture<HttpResponse<String>> firstResponse = client.sendAsync(
        request("PUT", "/templates/" + enc(id), first.toString(), "\"1\""), HttpResponse.BodyHandlers.ofString());
    try {
      assertTrue(firstWriteStored.await(HANG_BOUND.toSeconds(), TimeUnit.SECONDS), "first content update must be committed before the second read");
      HttpResponse<String> read = send("GET", "/templates/" + enc(id), null, null);
      assertEquals(200, read.statusCode(), read.body());
      assertEquals("First writer", JsonMapper.STRICT_MAPPER.readTree(read.body()).path("schema:name").asText());
      HttpResponse<String> newer = send("PUT", "/templates/" + enc(id), second.toString(),
          read.headers().firstValue("ETag").orElseThrow());
      assertEquals(200, newer.statusCode(), newer.body());
      assertEquals("Second writer", folders.findArtifactById(artifactId(id)).getName());
    } finally {
      releaseFirstReply.countDown();
    }
    HttpResponse<String> earlier = firstResponse.get(HANG_BOUND.toSeconds(), TimeUnit.SECONDS);
    assertEquals(200, earlier.statusCode(), earlier.body());
    assertEquals("Second writer", documents.get(id).body().path("schema:name").asText());
    assertEquals("Second writer", folders.findArtifactById(artifactId(id)).getName(),
        "the earlier HTTP reply must not project stale metadata over the already committed successor");
  }

  @Test
  void aCommittedSaveKeepsItsDerivedWorkWhenSearchIsUnavailable() throws Exception {
    String id = createTemplate("Before index outage");
    makeSearchUnavailable();
    try {
      ObjectNode content = documents.get(id).body().deepCopy().put("schema:name", "Committed during outage");
      var saved = send("PUT", "/templates/" + enc(id), content.toString(), "\"1\"");
      assertEquals(200, saved.statusCode(), saved.body());
      assertEquals("Committed during outage", folders.findArtifactById(artifactId(id)).getName());
      assertEquals("Committed during outage", documents.get(id).body().path("schema:name").asText());
      var neo = org.metadatacenter.server.neo4j.Neo4jConfig.fromCedarConfig(config);
      try (var driver = org.neo4j.driver.GraphDatabase.driver(neo.getUri(),
          org.neo4j.driver.AuthTokens.basic(neo.getUserName(), neo.getUserPassword())); var session = driver.session()) {
        var job = session.run("MATCH (j:CedarVersionProjection {resourceId:$id}) RETURN j.content AS content",
            Map.of("id", id)).single();
        assertEquals("Committed during outage", JsonMapper.STRICT_MAPPER.readTree(job.get("content").asString())
            .path("schema:name").asText());
        assertEquals(0, session.run("MATCH (j:CedarArtifactRestoreOutbox {resourceId:$id}) RETURN count(j) AS n",
            Map.of("id", id)).single().get("n").asInt(), "committed graph work must not be compensated");
        var next = content.deepCopy().put("schema:name", "Successor during outage");
        assertEquals(200, send("PUT", "/templates/" + enc(id), next.toString(), "\"2\"").statusCode());
        var successor = session.run("MATCH (j:CedarVersionProjection {resourceId:$id}) RETURN j.content AS content",
            Map.of("id", id)).single();
        assertEquals("Successor during outage", JsonMapper.STRICT_MAPPER.readTree(successor.get("content").asString())
            .path("schema:name").asText(), "recovery must retain the last committed document");
      }
    } finally {
      makeSearchAvailable();
    }
  }

  @Test
  void aCopyCleansUpItsDocumentWhenTheDestinationDisappears() throws Exception {
    String source = createTemplate("Copy source");
    FolderServerFolder target = new FolderServerFolder();
    target.setName("Disposable copy destination");
    target.setDescription("Removed after authorization and content creation");
    CedarFolderId targetId = config.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    assertNotNull(folders.createFolderAsChildOfId(target, home, targetId));
    afterPost = () -> assertTrue(folders.deleteFolderById(targetId));
    ObjectNode command = JsonMapper.MAPPER.createObjectNode().put("@id", source)
        .put("targetFolderId", targetId.getId()).put("nameTemplate", "Copy of {{name}}");
    HttpResponse<String> copy = send("POST", "/command/copy-artifact-to-folder", command.toString(), null);
    assertTrue(copy.statusCode() >= 400, copy.body());
    assertNotNull(copiedId, "the content service created a document before the destination disappeared");
    assertNull(folders.findArtifactById(artifactId(copiedId)), "the copy has no workspace node");
    assertFalse(documents.containsKey(copiedId), "a refused copy must discard the newly created content-store orphan");
  }

  @ParameterizedTest
  @ValueSource(strings = {"create", "copy", "draft"})
  void failedCreationAndFailedCleanupRecoverThroughANewRelay(String operation) throws Exception {
    String source = createTemplate("Durable cleanup source");
    if (operation.equals("draft")) publish(source);
    FolderServerFolder target = new FolderServerFolder();
    target.setName("Destination removed during " + operation);
    target.setDescription("Failed-create recovery");
    CedarFolderId targetId = config.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    assertNotNull(folders.createFolderAsChildOfId(target, home, targetId));
    refuseCleanup = true;
    compressedCreationValidator = true;
    afterPost = () -> assertTrue(folders.deleteFolderById(targetId));
    ObjectNode command;
    String path;
    if (operation.equals("copy")) {
      command = JsonMapper.MAPPER.createObjectNode().put("@id", source)
          .put("targetFolderId", targetId.getId()).put("nameTemplate", "Copy of {{name}}");
      path = "/command/copy-artifact-to-folder";
    } else if (operation.equals("draft")) {
      command = JsonMapper.MAPPER.createObjectNode().put("@id", source)
          .put("folderId", targetId.getId()).put("newVersion", "0.0.2");
      path = "/command/create-draft-artifact";
    } else {
      command = documents.get(source).body().deepCopy(); command.putNull("@id");
      path = "/templates?folder_id=" + enc(targetId.getId());
    }
    var failed = send("POST", path, command.toString(), null);
    assertTrue(failed.statusCode() >= 400, failed.body());
    String orphan = copiedId;
    assertNotNull(orphan);
    assertNull(folders.findArtifactById(artifactId(orphan)));
    assertTrue(documents.containsKey(orphan), "the injected outage must prevent immediate cleanup");
    String job = cleanupJob(orphan);
    assertNotNull(job, "failed cleanup must survive the request");
    afterPost = null; refuseCleanup = false;
    try (var restarted = new org.metadatacenter.server.resource.ArtifactCreateCleanupService(config,
        CedarDataServices.getInstance().getNeoUserService())) {
      restarted.cleanupNow(job, CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config)));
    }
    assertFalse(documents.containsKey(orphan), "a fresh relay must delete the exact unregistered revision");
    assertNull(cleanupJob(orphan));
    assertTrue(documents.containsKey(source), "the source must survive compensation of its derivative");
  }

  /**
   * A copy or draft written at the identity its caller chose, whose graph registration then fails
   * because the destination disappeared. The document is removed and the identity is left free, so the
   * caller's retry with the same identity, into a folder that exists, creates there.
   */
  @ParameterizedTest
  @ValueSource(strings = {"copy", "draft"})
  void aGraphFailureAfterAWriteAtASuppliedIdentityLeavesTheIdentityFree(String operation) throws Exception {
    String source = createTemplate("Supplied identity source for " + operation);
    if (operation.equals("draft")) publish(source);
    FolderServerFolder target = new FolderServerFolder();
    target.setName("Destination removed under a supplied " + operation + " identity");
    target.setDescription("Removed after the content write");
    CedarFolderId targetId = config.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    assertNotNull(folders.createFolderAsChildOfId(target, home, targetId));
    String identity = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    afterPost = () -> assertTrue(folders.deleteFolderById(targetId));

    var failed = send("POST", commandPath(operation), command(operation, source, targetId, identity).toString(), null);

    assertTrue(failed.statusCode() >= 400, failed.body());
    assertEquals(identity, copiedId, "the content was not written at the identity the caller chose");
    assertNull(folders.findArtifactById(artifactId(identity)), "the failed write left a workspace node");
    assertFalse(documents.containsKey(identity), "the failed write left its document behind");
    assertNull(cleanupJob(identity), "the cleanup did not finish");

    afterPost = null;
    var retried = send("POST", commandPath(operation), command(operation, source, home, identity).toString(), null);

    assertEquals(201, retried.statusCode(), retried.body());
    assertEquals(identity, JsonMapper.STRICT_MAPPER.readTree(retried.body()).path("@id").asText());
    assertNotNull(folders.findArtifactById(artifactId(identity)));
    assertTrue(documents.containsKey(identity));
  }

  /**
   * A create at the identity its caller chose loses its answer, reading the identity back finds
   * nothing, and the document is stored only afterwards. The create's cleanup job has held the identity
   * since before the write, so the relay removes the late document, and the caller's retry at the
   * identity then creates there.
   */
  @ParameterizedTest
  @ValueSource(strings = {"create", "copy", "draft"})
  void aWriteStoredAfterItsLostAnswerWasReadBackIsRemovedByTheRelay(String operation) throws Exception {
    String source = createTemplate("Late write source for " + operation);
    if (operation.equals("draft")) publish(source);
    String identity = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    holdingTheNextCreate = true;

    var lost = createAt(operation, source, identity);

    assertTrue(lost.statusCode() >= 500, lost.body());
    assertTrue(heldCreates.containsKey(identity), "the write never reached the artifact server");
    assertFalse(documents.containsKey(identity), "reading the identity back found the write");
    String job = cleanupJob(identity);
    assertNotNull(job, "the create's cleanup job does not hold the identity it wrote at");

    documents.put(identity, new Stored(heldCreates.remove(identity), 1));
    try (var relay = new org.metadatacenter.server.resource.ArtifactCreateCleanupService(config,
        CedarDataServices.getInstance().getNeoUserService())) {
      relay.cleanupNow(job, CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config)));
    }

    assertFalse(documents.containsKey(identity), "the relay did not remove the unregistered document");
    assertNull(cleanupJob(identity), "the cleanup did not finish");
    assertNull(folders.findArtifactById(artifactId(identity)));

    var retried = createAt(operation, source, identity);

    assertEquals(201, retried.statusCode(), retried.body());
    assertNotNull(folders.findArtifactById(artifactId(identity)));
    assertTrue(documents.containsKey(identity));
    assertNull(cleanupJob(identity), "registration did not retire the retry's cleanup job");
  }

  /** Creates at a chosen identity, by PUT or as the copy or draft of a source. */
  private static HttpResponse<String> createAt(String operation, String source, String identity) throws Exception {
    if (operation.equals("create")) {
      ObjectNode body = documents.get(source).body().deepCopy().put("@id", identity)
          .put("schema:name", "Created at a chosen identity");
      return send("PUT", "/templates/" + enc(identity), body.toString(), null);
    }
    return send("POST", commandPath(operation), command(operation, source, home, identity).toString(), null);
  }

  private static String commandPath(String operation) {
    return operation.equals("copy") ? "/command/copy-artifact-to-folder" : "/command/create-draft-artifact";
  }

  private static ObjectNode command(String operation, String source, CedarFolderId folder, String identity) {
    return operation.equals("copy")
        ? JsonMapper.MAPPER.createObjectNode().put("@id", source).put("targetFolderId", folder.getId())
            .put("nameTemplate", "Copy of {{name}}").put("copyId", identity)
        : JsonMapper.MAPPER.createObjectNode().put("@id", source).put("folderId", folder.getId())
            .put("newVersion", "0.0.2").put("draftId", identity);
  }

  private static void makeSearchUnavailable() throws Exception {
    NodeIndexingService index = org.mockito.Mockito.mock(NodeIndexingService.class);
    var outage = new org.metadatacenter.exception.CedarProcessingException("search unavailable");
    org.mockito.Mockito.doThrow(outage).when(index)
        .indexDocument(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    org.mockito.Mockito.doThrow(outage).when(index).removeDocumentFromIndex(org.mockito.ArgumentMatchers.any());
    AbstractResourceServerResource.injectServices(index,
        new IndexUtils(config).getNodeSearchingService(), ClassScopedSearchPermissionServices.open(config));
  }

  private static void makeSearchAvailable() {
    AbstractResourceServerResource.injectServices(new NoOpNodeIndexingService(config),
        new IndexUtils(config).getNodeSearchingService(), ClassScopedSearchPermissionServices.open(config));
  }

  /**
   * An artifact created while search is unavailable is created all the same. Its registration recorded the document
   * it still needs, which the relay writes once search answers.
   */
  @ParameterizedTest
  @ValueSource(strings = {"create", "copy", "draft"})
  void anArtifactCreatedDuringASearchOutageIsIndexedAfterwards(String operation) throws Exception {
    String source = createTemplate("Created during outage by " + operation);
    if (operation.equals("draft")) publish(source);
    String created = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    makeSearchUnavailable();
    try {
      var answer = createAt(operation, source, created);

      assertEquals(201, answer.statusCode(), answer.body());
      assertNotNull(folders.findArtifactById(artifactId(created)));
      assertTrue(documents.containsKey(created), "a search outage must not undo a committed registration");
      assertNull(cleanupJob(created), "registration must retire cleanup before downstream calls");
      assertEquals(1, projectionJobs(created), "the search document stays recorded as pending work");
    } finally {
      makeSearchAvailable();
    }

    NoOpNodeIndexingService recovered = new NoOpNodeIndexingService(config);
    try (var relay = new org.metadatacenter.cedar.resource.version.VersionProjectionService(config,
        TestAuthUtil.getInMemoryUserService(config), recovered)) {
      // The server's own relay may hold the job for a moment, so a pass can leave it for the next.
      long deadline = System.nanoTime() + HANG_BOUND.toNanos();
      while (projectionJobs(created) > 0 && System.nanoTime() < deadline) {
        relay.completePending(recovered, CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config)));
        Thread.sleep(20);
      }
    }
    assertEquals(0, projectionJobs(created));
    assertTrue(recovered.wasIndexed(created));
  }

  /**
   * A change to an element offers to update the templates that include it. A new template has to be among them from
   * the start, without waiting for a first save.
   */
  @ParameterizedTest
  @ValueSource(strings = {"create", "copy", "draft"})
  void aNewTemplateIsListedByTheElementItIncludes(String operation) throws Exception {
    String element = createElement("Included by " + operation);
    String source = createTemplate("Includes an element, by " + operation);
    include(source, element);
    if (operation.equals("draft")) publish(source);
    String created = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);

    var answer = createAt(operation, source, created);

    assertEquals(201, answer.statusCode(), answer.body());
    assertTrue(templatesIncluding(element).contains(created));
  }

  /** What a copy or a draft includes is part of its pending work, so an outage does not lose it. */
  @ParameterizedTest
  @ValueSource(strings = {"create", "copy", "draft"})
  void theDocumentOfANewTemplateIsCommittedWithItsProjection(String operation) throws Exception {
    String element = createElement("Included during outage by " + operation);
    String source = createTemplate("Includes an element during outage, by " + operation);
    include(source, element);
    if (operation.equals("draft")) publish(source);
    String created = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    makeSearchUnavailable();
    try {
      var answer = createAt(operation, source, created);

      assertEquals(201, answer.statusCode(), answer.body());
      assertEquals(documents.get(created).body(), projectionContent(created));
    } finally {
      makeSearchAvailable();
    }
  }

  /**
   * A folder has no projection job. Each change to one commits an event with it instead, from which the worker writes
   * or removes the folder's search document.
   */
  @Test
  void aFolderChangedDuringASearchOutageLeavesAnEventForEachChange() throws Exception {
    makeSearchUnavailable();
    try (var outbox = new org.metadatacenter.server.search.permission.SearchPermissionOutboxReader(config)) {
      ObjectNode body = JsonMapper.MAPPER.createObjectNode().put("folderId", home.getId())
          .put("schema:name", "Created during outage").put("schema:description", "Search was unavailable");
      var created = send("POST", "/folders", body.toString(), null);
      assertEquals(201, created.statusCode(), created.body());
      String id = JsonMapper.STRICT_MAPPER.readTree(created.body()).path("@id").asText();
      assertEquals(1, outbox.eventsFor(id).size(), "create");

      body.put("schema:name", "Renamed during outage").remove("folderId");
      var renamed = send("PUT", "/folders/" + enc(id), body.toString(), etagOf(id));
      assertEquals(200, renamed.statusCode(), renamed.body());
      assertEquals(2, outbox.eventsFor(id).size(), "rename");

      for (boolean open : new boolean[]{true, false}) {
        var changed = client.send(HttpRequest.newBuilder(request("PATCH", "/folders/" + enc(id),
                "{\"isOpen\":" + open + "}", etagOf(id)), (name, value) -> !name.equalsIgnoreCase("Content-Type"))
            .header("Content-Type", "application/merge-patch+json").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, changed.statusCode(), changed.body());
        assertEquals(open ? 3 : 4, outbox.eventsFor(id).size(), "open: " + open);
      }

      var refused = send("DELETE", "/folders/" + enc(id), null, "\"99\"");
      assertEquals(412, refused.statusCode(), refused.body());
      assertEquals(4, outbox.eventsFor(id).size(), "a refused change commits no event");
      var deleted = send("DELETE", "/folders/" + enc(id), null, etagOf(id));
      assertEquals(204, deleted.statusCode(), deleted.body());
      assertEquals(5, outbox.eventsFor(id).size(), "delete");
      // A change of openness reaches everything beneath the folder, since whether OpenView serves a resource
      // depends on the folders above it. Every other change concerns the folder's own document. Events committed
      // in the same millisecond have no reliable order, so the types are counted.
      var resource = org.metadatacenter.server.search.SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED;
      var folder = org.metadatacenter.server.search.SearchPermissionQueueEventType.FOLDER_PERMISSION_CHANGED;
      var events = outbox.eventsFor(id);
      assertEquals(Map.of(resource, 3L, folder, 2L), events.stream().collect(
          java.util.stream.Collectors.groupingBy(type -> type, java.util.stream.Collectors.counting())));
    } finally {
      makeSearchAvailable();
    }
  }

  private static String etagOf(String folderId) throws Exception {
    return send("GET", "/folders/" + enc(folderId), null, null).headers().firstValue("ETag").orElseThrow();
  }

  private static int projectionJobs(String id) {
    var neo = org.metadatacenter.server.neo4j.Neo4jConfig.fromCedarConfig(config);
    try (var driver = org.neo4j.driver.GraphDatabase.driver(neo.getUri(),
        org.neo4j.driver.AuthTokens.basic(neo.getUserName(), neo.getUserPassword())); var session = driver.session()) {
      return session.run("MATCH (j:CedarVersionProjection {resourceId:$id}) RETURN count(j) AS n", Map.of("id", id))
          .single().get("n").asInt();
    }
  }

  private static String cleanupJob(String id) {
    var neo = org.metadatacenter.server.neo4j.Neo4jConfig.fromCedarConfig(config);
    try (var driver = org.neo4j.driver.GraphDatabase.driver(neo.getUri(),
        org.neo4j.driver.AuthTokens.basic(neo.getUserName(), neo.getUserPassword())); var session = driver.session()) {
      var result = session.run("MATCH (j:CedarArtifactCreateCleanup {resourceId:$id}) RETURN j.jobId AS job",
          Map.of("id", id));
      return result.hasNext() ? result.single().get("job").asString() : null;
    }
  }

  @Test
  void sequentialEditsKeepContentAndGraphInAgreement() throws Exception {
    String id = createTemplate("Sequential control");
    for (String name : new String[]{"First sequential edit", "Second sequential edit"}) {
      Stored before = documents.get(id);
      ObjectNode edited = before.body().deepCopy();
      edited.put("schema:name", name);
      HttpResponse<String> result = send("PUT", "/templates/" + enc(id), edited.toString(), before.etag());
      assertEquals(200, result.statusCode(), result.body());
      assertEquals(name, documents.get(id).body().path("schema:name").asText());
      assertEquals(name, folders.findArtifactById(artifactId(id)).getName());
    }
  }

  private static String createTemplate(String name) {
    String id = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(id); template.setName(name); template.setDescription("Cross-store audit");
    template.setVersion("0.0.1"); template.setPublicationStatus("bibo:draft");
    template.setLatestVersion(true); template.setLatestDraftVersion(true); template.setLatestPublishedVersion(false);
    assertNotNull(folders.createResourceAsChildOfId(template, home));
    documents.put(id, new Stored(JsonMapper.MAPPER.createObjectNode().put("@id", id)
        .put("@type", "https://schema.metadatacenter.org/core/Template")
        .put("schema:name", name).put("schema:description", "Cross-store audit")
        .put("pav:version", "0.0.1").put("bibo:status", "bibo:draft"), 1));
    return id;
  }

  private static String createElement(String name) {
    String id = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.ELEMENT);
    FolderServerElement element = new FolderServerElement();
    element.setId(id); element.setName(name); element.setDescription("Cross-store audit");
    element.setVersion("0.0.1"); element.setPublicationStatus("bibo:draft");
    element.setLatestVersion(true); element.setLatestDraftVersion(true); element.setLatestPublishedVersion(false);
    assertNotNull(folders.createResourceAsChildOfId(element, home));
    return id;
  }

  /** Embeds an element in a stored template, without a save that would record the inclusion. */
  private static void include(String template, String element) {
    documents.get(template).body().putObject("properties").putObject("Included")
        .put("type", "object").put("@type", "https://schema.metadatacenter.org/core/TemplateElement").put("@id", element);
  }

  private static java.util.Set<String> templatesIncluding(String element) throws Exception {
    var answer = send("POST", "/inclusion-subgraphs/query",
        JsonMapper.MAPPER.createObjectNode().put("@id", element).toString(), null);
    assertEquals(200, answer.statusCode(), answer.body());
    var ids = new java.util.HashSet<String>();
    JsonMapper.STRICT_MAPPER.readTree(answer.body()).path("templates").fieldNames().forEachRemaining(ids::add);
    return ids;
  }

  private static com.fasterxml.jackson.databind.JsonNode projectionContent(String id) throws Exception {
    var neo = org.metadatacenter.server.neo4j.Neo4jConfig.fromCedarConfig(config);
    try (var driver = org.neo4j.driver.GraphDatabase.driver(neo.getUri(),
        org.neo4j.driver.AuthTokens.basic(neo.getUserName(), neo.getUserPassword())); var session = driver.session()) {
      var content = session.run("MATCH (j:CedarVersionProjection {resourceId:$id}) RETURN j.content AS content",
          Map.of("id", id)).single().get("content");
      return content.isNull() ? null : JsonMapper.STRICT_MAPPER.readTree(content.asString());
    }
  }

  /** Publishes a template in the graph and in the content store, so that a draft can follow it. */
  private static void publish(String source) {
    folders.updateArtifactById(artifactId(source), CedarResourceType.TEMPLATE,
        Map.of(org.metadatacenter.server.neo4j.cypher.NodeProperty.PUBLICATION_STATUS, "bibo:published",
            org.metadatacenter.server.neo4j.cypher.NodeProperty.VERSION, "0.0.1"));
    documents.get(source).body().put("bibo:status", "bibo:published");
  }

  private static CedarArtifactId artifactId(String id) { return CedarArtifactId.build(id, CedarResourceType.TEMPLATE); }
  private static String enc(String id) { return URLEncoder.encode(id, StandardCharsets.UTF_8); }
  private static HttpRequest request(String method, String path, String body, String etag) {
    HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + server.getLocalPort() + path))
        .timeout(HANG_BOUND).header("Authorization", authorization).header("Content-Type", "application/json");
    if (etag != null) builder.header("If-Match", etag);
    return builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
  }
  private static HttpResponse<String> send(String method, String path, String body, String etag) throws Exception {
    return client.send(request(method, path, body, etag), HttpResponse.BodyHandlers.ofString());
  }

  private static void handleArtifact(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    String id = path.startsWith("/templates/") ? config.getLinkedDataUtil().resolveResourceId(CedarResourceType.TEMPLATE, path.substring("/templates/".length())) : null;
    String method = exchange.getRequestMethod();
    if (method.equals("POST")) {
      ObjectNode body = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(exchange.getRequestBody());
      copiedId = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
      body.put("@id", copiedId);
      Stored stored = new Stored(body, 1);
      documents.put(copiedId, stored);
      Runnable hook = afterPost;
      if (hook != null) hook.run();
      exchange.getResponseHeaders().set("Location", copiedId);
      respond(exchange, 201, stored);
      return;
    }
    Stored stored = id == null ? null : documents.get(id);
    if (stored == null && method.equals("PUT") && exchange.getRequestHeaders().getFirst("If-Match") == null) {
      // A PUT naming an identifier nothing holds creates there, as the artifact server's does.
      ObjectNode body = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(exchange.getRequestBody());
      if (holdingTheNextCreate) {
        holdingTheNextCreate = false;
        heldCreates.put(id, body);
        exchange.close();
        return;
      }
      copiedId = id;
      Stored created = new Stored(body, 1);
      documents.put(id, created);
      Runnable hook = afterPost;
      if (hook != null) hook.run();
      exchange.getResponseHeaders().set("Location", id);
      respond(exchange, 201, created);
      return;
    }
    if (stored == null) { respond(exchange, 404, null); return; }
    if (method.equals("GET")) { respond(exchange, 200, stored); return; }
    if (!stored.etag().equals(exchange.getRequestHeaders().getFirst("If-Match"))) {
      respond(exchange, 412, null); return;
    }
    if (method.equals("DELETE")) {
      if (refuseCleanup) { respond(exchange, 503, null); return; }
      documents.remove(id); respond(exchange, 204, null); return;
    }
    if (method.equals("PUT")) {
      ObjectNode body = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(exchange.getRequestBody());
      Stored replacement = new Stored(body, stored.revision() + 1);
      if (!documents.replace(id, stored, replacement)) { respond(exchange, 412, null); return; }
      if (body.path("schema:name").asText().equals(delayedName)) {
        firstWriteStored.countDown();
        try {
          if (!releaseFirstReply.await(HANG_BOUND.toSeconds(), TimeUnit.SECONDS)) throw new IOException("audit did not release delayed reply");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
      }
      respond(exchange, 200, replacement);
      return;
    }
    respond(exchange, 405, null);
  }

  private static void respond(HttpExchange exchange, int status, Stored stored) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    if (stored != null) {
      String validator = status == 201 && compressedCreationValidator
          ? "\"" + stored.revision() + "--gzip\"" : stored.etag();
      exchange.getResponseHeaders().set("ETag", validator);
    }
    byte[] bytes = (stored == null ? "{}" : stored.body().toString()).getBytes(StandardCharsets.UTF_8);
    // The next request on a connection that answered a 204 here gets no answer, which a PUT without
    // If-Match cannot repeat. Closing the connection makes the client open another.
    if (status == 204) exchange.getResponseHeaders().set("Connection", "close");
    exchange.sendResponseHeaders(status, status == 204 ? -1 : bytes.length);
    if (status != 204) exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
