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
import org.junit.jupiter.params.provider.EnumSource;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerElement;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.server.security.model.auth.CedarPermission;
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
 * <p>A saved field, element, template or other value constraint can pin an exact value-constraint
 * revision, and so can an artifact the caller cannot read. Before a recursive deletion deletes anything,
 * the resource server asks the artifact server which artifacts reference each value constraint in the
 * tree. It asks only when definition writes are enabled and the caller may delete value constraints;
 * otherwise every value constraint blocks the tree and the question is never sent. A referrer inside the
 * tree is deleted before the revision it references. A referrer outside the tree blocks that revision,
 * and the plan does not identify the referrer. An answer that is missing, incomplete or malformed makes
 * the inventory unavailable, so nothing is deleted.
 */
@Tag("integration")
class RecursiveValueConstraintDeletionTest {
  private record Stored(ObjectNode body, long revision) { String etag() { return "\"" + revision + "\""; } }

  /** How the stand-in artifact server answers the value-constraint reference question. */
  enum Answer {
    COMPLETE, FAILED, EMPTY_BODY, UNREADABLE, EMPTY_OBJECT, PARTIAL, NOT_AN_OBJECT, NOT_A_LIST, NULL_REFERRER,
    NON_TEXT_REFERRER
  }

  private static final Set<String> reservations = ConcurrentHashMap.newKeySet();
  private static final List<JsonNode> releaseRequests = new CopyOnWriteArrayList<>();
  private static volatile boolean refuseReservations;
  private static int checksUnderReservation;
  private static final String REFERENCES_PATH = "/value-constraints/deletion-references";
  private static final Map<String, Stored> documents = new ConcurrentHashMap<>();
  private static volatile Set<String> priorDeletionJobs = Set.of();
  private static final List<String> deleteRequests = new CopyOnWriteArrayList<>();
  /** The full identifier of each value constraint, mapped to the full identifiers of its referrers. */
  private static final Map<String, Set<String>> referrers = new ConcurrentHashMap<>();
  /** The selectors of every value-constraint reference question the artifact server received. */
  private static final List<List<String>> referenceQuestions = new CopyOnWriteArrayList<>();
  private static volatile Answer answer = Answer.COMPLETE;
  private static volatile String unavailableId;
  private static volatile String refusedDeleteId;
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
    valueConstraintDeletePermission(true);
    graph.close();
    completion.close();
    server.after();
    artifactServer.stop(0);
    artifactThreads.shutdownNow();
  }

  @BeforeEach
  void reset() {
    documents.clear();
    // The embedded graph spans test classes. The server can retry another class's pending
    // deletes during this test. Exclude only jobs that predate our freshly minted fixtures.
    try (var session = graph.session()) {
      priorDeletionJobs = Set.copyOf(session.run(
          "MATCH (j:CedarArtifactDeletionOutbox) RETURN DISTINCT j.resourceId AS id")
          .list(row -> row.get("id").asString()));
    }
    deleteRequests.clear();
    reservations.clear();
    releaseRequests.clear();
    refuseReservations = false;
    checksUnderReservation = 0;
    referrers.clear();
    referenceQuestions.clear();
    answer = Answer.COMPLETE;
    unavailableId = null;
    refusedDeleteId = null;
  }

  @AfterEach
  void restoreTheDeploymentSwitchAndPermissions() {
    definitionWrites(false);
    valueConstraintDeletePermission(true);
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
   * Grants or withdraws the test user's permission to delete value constraints, through the user service
   * that authenticates each request. Granting restores the fixture's own permissions.
   */
  private static void valueConstraintDeletePermission(boolean granted) {
    var fixture = TestAuthUtil.getTestUser1(config);
    var users = TestAuthUtil.getInMemoryUserService(config);
    List<String> permissions = new ArrayList<>(fixture.getPermissions());
    if (!granted) permissions.remove(CedarPermission.VALUE_CONSTRAINT_DELETE.getPermissionName());
    users.replaceRolesAndPermissions(CedarUserId.build(fixture.getId()), fixture.getRoles(), permissions);
    assertEquals(granted, users.findUser(CedarUserId.build(fixture.getId())).has(CedarPermission.VALUE_CONSTRAINT_DELETE),
        "the user service holds the intended permission");
  }

  /**
   * A tree whose value constraints are referenced only from inside it is deleted, draft and published
   * revisions alike. The plan asks once for the references of every value constraint, by request
   * identifier, and repeats the question when the confirmation repeats the inventory. Each referrer,
   * including a value constraint that references another, is deleted before the revision it references,
   * through the same revision-qualified deletion as any other artifact.
   */
  @Test
  void aTreeReferencedOnlyFromInsideIsDeletedReferrersFirst() throws Exception {
    definitionWrites(true);
    var root = folder("Internal root ", home);
    var sub = folder("Internal sub ", root);
    var deeper = folder("Internal deeper ", sub);
    String template = template(root);
    String instance = instance(template, sub);
    String draft = valueConstraint(deeper, "bibo:draft");
    String published = valueConstraint(sub, "bibo:published");
    String field = field(sub);
    String element = element(root);
    references(draft, field, published);
    references(published, element);

    JsonNode plan = plan(root);
    assertTrue(plan.path("allowed").asBoolean(), plan.toString());
    assertEquals(2, plan.path("counts").path("value-constraint").asInt(), plan.toString());
    assertEquals(0, plan.path("restrictedItems").asInt(), plan.toString());
    for (JsonNode item : plan.path("items")) assertTrue(item.path("deletable").asBoolean(), item.toString());
    assertEquals(1, referenceQuestions.size(), "one question covers the tree: " + referenceQuestions);
    assertEquals(Set.of(requestId(draft), requestId(published)), new HashSet<>(referenceQuestions.get(0)),
        "the question carries the request identifier of every value constraint in the tree");
    assertEquals(plan.path("token").asText(), plan(root).path("token").asText(), "an unchanged tree repeats its token");

    var reply = call(root, plan.path("token").asText());
    assertEquals(200, reply.statusCode(), reply.body());
    var outcome = JsonMapper.STRICT_MAPPER.readTree(reply.body());
    assertEquals("completed", outcome.path("status").asText(), reply.body());
    assertEquals(2, outcome.path("deleted").path("value-constraint").asInt(), reply.body());
    assertEquals(3, outcome.path("deleted").path("folder").asInt(), reply.body());
    assertEquals(4, referenceQuestions.size(), "two previews, confirmation and final check under reservation");
    assertEquals(1, checksUnderReservation);
    assertTrue(reservations.isEmpty(), "a completed deletion releases its reservation");
    assertEquals(1, releaseRequests.size(), "the store receives one release after the final DELETE");
    assertEquals(JsonMapper.STRICT_MAPPER.createArrayNode(), releaseRequests.get(0).path("ids"));

    assertDeletedBefore(field, draft);
    assertDeletedBefore(published, draft);
    assertDeletedBefore(element, published);
    assertDeletedBefore(instance, template);
    assertEquals(deleteRequests.size(), new HashSet<>(deleteRequests).size(), "each artifact is deleted once");
    for (String id : List.of(template, instance, draft, published, field, element)) {
      assertFalse(documents.containsKey(id), id);
      assertNull(folders.findArtifactById(org.metadatacenter.id.CedarUntypedArtifactId.build(id)), id);
    }
    for (CedarFolderId id : List.of(root, sub, deeper)) assertNull(folders.findFolderById(id), id.getId());
    assertNoDeletionJobs(List.of(template, instance, draft, published, field, element));
  }

  /**
   * A revision referenced from outside the tree is the one item that cannot be deleted. The plan and the
   * refused confirmation do not identify the outside referrer. Once the outside reference is gone, the
   * whole tree is deleted.
   */
  @Test
  void anOutsideReferrerBlocksTheRevisionWithoutBeingIdentified() throws Exception {
    definitionWrites(true);
    var root = folder("Outside root ", home);
    String template = template(root);
    String referenced = valueConstraint(root, "bibo:published");
    String free = valueConstraint(root, "bibo:draft");
    String insideField = field(root);
    String outsideField = field(home);
    references(referenced, insideField, outsideField);

    JsonNode plan = plan(root);
    assertFalse(plan.path("allowed").asBoolean(), plan.toString());
    assertEquals(1, plan.path("restrictedItems").asInt(), plan.toString());
    assertEquals(0, plan.path("protectedFolders").asInt(), plan.toString());
    assertFalse(itemWithId(plan, referenced).path("deletable").asBoolean(), plan.toString());
    for (JsonNode other : plan.path("items")) {
      if (!referenced.equals(other.path("id").asText())) {
        assertTrue(other.path("deletable").asBoolean(), "only the referenced revision blocks: " + other);
      }
    }
    assertNotLeaked(plan.toString(), outsideField);

    var reply = call(root, plan.path("token").asText());
    var outcome = blocked(reply);
    outcome.path("deleted").forEach(n -> assertEquals(0, n.asInt(), reply.body()));
    assertNotLeaked(reply.body(), outsideField);
    assertNothingDeleted(List.of(root), List.of(template, referenced, free, insideField));
    assertTrue(documents.containsKey(outsideField));

    references(referenced, insideField);
    JsonNode cleared = plan(root);
    assertTrue(cleared.path("allowed").asBoolean(), cleared.toString());
    var done = call(root, cleared.path("token").asText());
    assertEquals(200, done.statusCode(), done.body());
    assertEquals("completed", JsonMapper.STRICT_MAPPER.readTree(done.body()).path("status").asText(), done.body());
    assertDeletedBefore(insideField, referenced);
    assertNull(folders.findFolderById(root));
    assertTrue(documents.containsKey(outsideField), "an artifact outside the tree is never deleted");
    assertFalse(deleteRequests.contains(outsideField));
  }

  /**
   * While definition writes are disabled, or the caller may not delete value constraints, every value
   * constraint in the tree blocks it. The reference question is never sent, neither by the plan nor by
   * the confirmation, and the confirmation deletes nothing: not the instance that would go first, nor any
   * graph node, document or deletion job.
   */
  @ParameterizedTest(name = "status {0}, {1}")
  @CsvSource({"bibo:draft,writes-disabled", "bibo:published,writes-disabled",
      "bibo:draft,permission-denied", "bibo:published,permission-denied"})
  void aClosedGateBlocksTheTreeWithoutAskingForReferences(String status, String gate) throws Exception {
    definitionWrites(!gate.equals("writes-disabled"));
    if (gate.equals("permission-denied")) valueConstraintDeletePermission(false);
    var root = folder("Gated root ", home);
    var sub = folder("Gated sub ", root);
    var deeper = folder("Gated deeper ", sub);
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
    var outcome = blocked(reply);
    outcome.path("deleted").forEach(n -> assertEquals(0, n.asInt(), reply.body()));
    assertTrue(referenceQuestions.isEmpty(), "a closed gate never asks for references: " + referenceQuestions);
    assertNothingDeleted(List.of(root, sub, deeper), List.of(template, instance, constraint));
  }

  /**
   * Disabling definition writes after the preview refuses its confirmation. The confirmation repeats the
   * inventory, which no longer asks for references, and nothing is deleted.
   */
  @Test
  void aGateClosedAfterThePreviewRefusesTheConfirmation() throws Exception {
    definitionWrites(true);
    var root = folder("Closing root ", home);
    String template = template(root);
    String instance = instance(template, root);
    String constraint = valueConstraint(root, "bibo:published");
    JsonNode plan = plan(root);
    assertTrue(plan.path("allowed").asBoolean(), plan.toString());
    assertEquals(1, referenceQuestions.size());

    definitionWrites(false);
    var reply = call(root, plan.path("token").asText());
    assertEquals(409, reply.statusCode(), reply.body());
    String status = JsonMapper.STRICT_MAPPER.readTree(reply.body()).path("objects").path("outcome").path("status").asText();
    assertTrue(Set.of("changed", "blocked").contains(status), reply.body());
    assertEquals(1, referenceQuestions.size(), "the repeated inventory does not ask once the gate is closed");
    assertNothingDeleted(List.of(root), List.of(template, instance, constraint));
  }

  /**
   * A confirmation issued before a value constraint arrived is stale. A fresh inventory includes it, and
   * a folder without value constraints neither asks for references nor counts them. Once the value
   * constraint has moved out of the tree, the rest of the tree is deleted and the value constraint is left
   * untouched.
   */
  @Test
  void aValueConstraintThatArrivesAfterConfirmationMakesItStale() throws Exception {
    definitionWrites(true);
    var root = folder("Arrival root ", home);
    var sub = folder("Arrival sub ", root);
    String template = template(root);
    String instance = instance(template, sub);
    JsonNode clean = plan(root);
    assertTrue(clean.path("allowed").asBoolean(), clean.toString());
    assertEquals(List.of("folder", "template", "element", "field", "instance"), fieldNames(clean.path("counts")),
        "a folder without value constraints keeps its counts");
    assertTrue(referenceQuestions.isEmpty(), "a folder without value constraints asks nothing: " + referenceQuestions);

    String constraint = valueConstraint(sub, "bibo:published");
    var stale = call(root, clean.path("token").asText());
    assertEquals(409, stale.statusCode(), stale.body());
    assertEquals("changed", JsonMapper.STRICT_MAPPER.readTree(stale.body())
        .path("objects").path("outcome").path("status").asText(), stale.body());
    JsonNode arrived = plan(root);
    assertTrue(arrived.path("allowed").asBoolean(), arrived.toString());
    assertEquals(1, arrived.path("counts").path("value-constraint").asInt(), arrived.toString());
    assertNotEquals(clean.path("token").asText(), arrived.path("token").asText());
    assertNothingDeleted(List.of(root, sub), List.of(template, instance, constraint));

    assertTrue(folders.moveResource(CedarValueConstraintId.build(constraint), home));
    var moved = call(root, arrived.path("token").asText());
    assertEquals(409, moved.statusCode(), moved.body());
    assertTrue(deleteRequests.isEmpty(), "a stale confirmation deletes nothing: " + deleteRequests);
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

  /**
   * The token covers the references. A reference that appears inside the tree, with nothing else changed,
   * makes an earlier confirmation stale; one that appears outside blocks; and once it is gone, the
   * preview repeats the token it gave for the same references.
   */
  @Test
  void changedReferencesChangeTheToken() throws Exception {
    definitionWrites(true);
    var root = folder("Changing root ", home);
    String field = field(root);
    String constraint = valueConstraint(root, "bibo:draft");
    String outsideField = field(home);

    String unreferenced = plan(root).path("token").asText();
    references(constraint, field);
    JsonNode inside = plan(root);
    assertTrue(inside.path("allowed").asBoolean(), inside.toString());
    assertNotEquals(unreferenced, inside.path("token").asText(), "an inside reference changes the token");
    var stale = call(root, unreferenced);
    assertEquals(409, stale.statusCode(), stale.body());
    assertEquals("changed", JsonMapper.STRICT_MAPPER.readTree(stale.body())
        .path("objects").path("outcome").path("status").asText(), stale.body());
    assertNothingDeleted(List.of(root), List.of(field, constraint));

    references(constraint, field, outsideField);
    JsonNode outside = plan(root);
    assertFalse(outside.path("allowed").asBoolean(), outside.toString());
    assertNotEquals(inside.path("token").asText(), outside.path("token").asText());
    assertNotLeaked(outside.toString(), outsideField);
    var refused = call(root, inside.path("token").asText());
    assertEquals(409, refused.statusCode(), refused.body());
    assertNotLeaked(refused.body(), outsideField);
    assertNothingDeleted(List.of(root), List.of(field, constraint));

    references(constraint, field);
    JsonNode again = plan(root);
    assertEquals(inside.path("token").asText(), again.path("token").asText(), "the same references repeat the token");
    var reply = call(root, again.path("token").asText());
    assertEquals(200, reply.statusCode(), reply.body());
    assertEquals("completed", JsonMapper.STRICT_MAPPER.readTree(reply.body()).path("status").asText(), reply.body());
    assertDeletedBefore(field, constraint);
    assertTrue(documents.containsKey(outsideField));
  }

  /**
   * An answer to the reference question that failed, is empty, cannot be read, omits a value constraint or
   * has the wrong form makes the inventory unavailable. The preview and a confirmation with an earlier
   * token are refused alike, without identifying any value constraint, and nothing is deleted. The same
   * token confirms once the answer is complete again.
   */
  @ParameterizedTest(name = "{0}")
  @EnumSource(value = Answer.class, names = "COMPLETE", mode = EnumSource.Mode.EXCLUDE)
  void anIncompleteAnswerMakesTheInventoryUnavailable(Answer incomplete) throws Exception {
    definitionWrites(true);
    var root = folder("Unanswered root ", home);
    String template = template(root);
    String field = field(root);
    String first = valueConstraint(root, "bibo:draft");
    String second = valueConstraint(root, "bibo:published");
    references(first, field);
    String token = plan(root).path("token").asText();

    answer = incomplete;
    int asked = referenceQuestions.size();
    for (var reply : List.of(call(root, null), call(root, token))) {
      assertInventoryUnavailable(reply);
      for (String id : List.of(first, second, field)) assertNotLeaked(reply.body(), id);
    }
    assertTrue(referenceQuestions.size() > asked, "the refusal follows an actual question");
    assertNothingDeleted(List.of(root), List.of(template, field, first, second));

    answer = Answer.COMPLETE;
    var reply = call(root, token);
    assertEquals(200, reply.statusCode(), reply.body());
    assertEquals("completed", JsonMapper.STRICT_MAPPER.readTree(reply.body()).path("status").asText(), reply.body());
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
      assertInventoryUnavailable(reply);
      assertFalse(reply.body().contains(constraint), "a refusal does not identify the value constraint");
    }
    assertNothingDeleted(List.of(root), List.of(template, constraint));
  }

  /**
   * The artifact server checks references again when it deletes a revision. If it refuses, the deletion
   * stops there: the referrers and other artifacts already deleted stay deleted, the value constraint and
   * the folders remain, and no deletion job is left to retry the refused deletion later.
   */
  @Test
  void aRefusedValueConstraintDeletionStopsTheTree() throws Exception {
    definitionWrites(true);
    var root = folder("Refused root ", home);
    var sub = folder("Refused sub ", root);
    String template = template(root);
    String instance = instance(template, sub);
    String field = field(sub);
    String constraint = valueConstraint(sub, "bibo:published");
    references(constraint, field);
    JsonNode plan = plan(root);
    assertTrue(plan.path("allowed").asBoolean(), plan.toString());

    refusedDeleteId = constraint;
    var reply = call(root, plan.path("token").asText());
    assertEquals(200, reply.statusCode(), reply.body());
    var outcome = JsonMapper.STRICT_MAPPER.readTree(reply.body());
    assertEquals("stopped", outcome.path("status").asText(), reply.body());
    assertEquals("FOLDER_DELETE_ARTIFACT_REFUSED", outcome.path("code").asText(), reply.body());
    assertEquals(1, outcome.path("deleted").path("instance").asInt(), reply.body());
    assertEquals(1, outcome.path("deleted").path("template").asInt(), reply.body());
    assertEquals(1, outcome.path("deleted").path("field").asInt(), reply.body());
    assertEquals(0, outcome.path("deleted").path("value-constraint").asInt(), reply.body());
    assertEquals(0, outcome.path("deleted").path("folder").asInt(), reply.body());
    assertEquals(constraint, deleteRequests.get(deleteRequests.size() - 1), "the refusal stops the deletion");
    assertDeletedBefore(field, constraint);
    assertTrue(documents.containsKey(constraint));
    assertNotNull(folders.findArtifactById(CedarValueConstraintId.build(constraint)));
    assertNotNull(folders.findFolderById(root));
    assertNotNull(folders.findFolderById(sub));
    assertNoDeletionJobs(List.of(constraint));
  }

  // Assertions

  private static void assertNothingDeleted(List<CedarFolderId> folderIds, List<String> artifactIds) {
    assertTrue(deleteRequests.isEmpty(), "the document store received deletions: " + deleteRequests);
    for (CedarFolderId id : folderIds) assertNotNull(folders.findFolderById(id), id.getId());
    for (String id : artifactIds) {
      assertTrue(documents.containsKey(id), id);
      assertNotNull(folders.findArtifactById(org.metadatacenter.id.CedarUntypedArtifactId.build(id)), id);
    }
    List<String> ids = new ArrayList<>(artifactIds);
    folderIds.forEach(f -> ids.add(f.getId()));
    assertNoDeletionJobs(ids);
  }

  private static void assertNoDeletionJobs(List<String> ids) {
    try (var session = graph.session()) {
      long pending = session.run("MATCH (j:CedarArtifactDeletionOutbox) WHERE j.resourceId IN $ids RETURN count(j) AS n",
          Map.of("ids", ids)).single().get("n").asLong();
      assertEquals(0, pending, "no deletion job is left for " + ids);
    }
  }

  private static void assertDeletedBefore(String first, String second) {
    int a = deleteRequests.indexOf(first), b = deleteRequests.indexOf(second);
    assertTrue(a >= 0 && b >= 0 && a < b, first + " must be deleted before " + second + ": " + deleteRequests);
  }

  /** A plan or refusal must not identify an artifact by its full identifier or its request identifier. */
  private static void assertNotLeaked(String body, String id) {
    assertFalse(body.contains(id), "the body identifies " + id + ": " + body);
    assertFalse(body.contains(requestId(id)), "the body identifies " + id + ": " + body);
  }

  private static JsonNode blocked(HttpResponse<String> reply) throws IOException {
    assertEquals(409, reply.statusCode(), reply.body());
    var body = JsonMapper.STRICT_MAPPER.readTree(reply.body());
    assertEquals("folderCanNotBeDeleted", body.path("errorKey").asText(), reply.body());
    var outcome = body.path("objects").path("outcome");
    assertEquals("blocked", outcome.path("status").asText(), reply.body());
    assertEquals("FOLDER_DELETE_BLOCKED", outcome.path("code").asText(), reply.body());
    return outcome;
  }

  private static void assertInventoryUnavailable(HttpResponse<String> reply) throws IOException {
    assertEquals(409, reply.statusCode(), reply.body());
    var body = JsonMapper.STRICT_MAPPER.readTree(reply.body());
    assertEquals("The complete inventory could not be checked. Refresh and try again.",
        body.path("message").asText(), reply.body());
    assertTrue(body.path("objects").isEmpty(), reply.body());
  }

  private static JsonNode itemOfType(JsonNode plan, String type) {
    for (JsonNode item : plan.path("items")) if (item.path("type").asText().equals(type)) return item;
    throw new AssertionError("No " + type + " in " + plan);
  }

  private static JsonNode itemWithId(JsonNode plan, String id) {
    for (JsonNode item : plan.path("items")) if (item.path("id").asText().equals(id)) return item;
    throw new AssertionError("No " + id + " in " + plan);
  }

  private static List<String> fieldNames(JsonNode object) {
    List<String> names = new ArrayList<>();
    object.fieldNames().forEachRemaining(names::add);
    return names;
  }

  private static String requestId(String id) {
    return config.getLinkedDataUtil().resourceRequestId(id);
  }

  // Fixtures

  /** Replaces the referrers of a value constraint with the given full identifiers. */
  private static void references(String constraint, String... referrerIds) {
    referrers.put(constraint, new LinkedHashSet<>(List.of(referrerIds)));
  }

  private static CedarFolderId folder(String name, CedarFolderId parent) {
    var node = new FolderServerFolder();
    node.setName(name + UUID.randomUUID());
    var id = CedarFolderId.build(config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FOLDER));
    return folders.createFolderAsChildOfId(node, parent, id).getResourceId();
  }

  private static String schemaArtifact(FolderServerSchemaArtifact node, CedarResourceType type, CedarFolderId parent) {
    String id = config.getLinkedDataUtil().buildNewLinkedDataId(type);
    node.setId(id); node.setName(id); node.setVersion("0.0.1"); node.setPublicationStatus("bibo:draft");
    assertNotNull(folders.createResourceAsChildOfId(node, parent));
    documents.put(id, new Stored(JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id), 1));
    return id;
  }

  private static String template(CedarFolderId parent) {
    return schemaArtifact(new FolderServerTemplate(), CedarResourceType.TEMPLATE, parent);
  }

  private static String field(CedarFolderId parent) {
    return schemaArtifact(new FolderServerField(), CedarResourceType.FIELD, parent);
  }

  private static String element(CedarFolderId parent) {
    return schemaArtifact(new FolderServerElement(), CedarResourceType.ELEMENT, parent);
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

  @Test
  void aReservationFailureReleasesThePartialAcquisitionAndLeavesTheTreeIntact() throws Exception {
    definitionWrites(true);
    var root = folder("Concurrent operation ", home);
    String template = template(root);
    String constraint = valueConstraint(root, "bibo:published");
    JsonNode plan = plan(root);
    assertTrue(plan.path("allowed").asBoolean(), plan::toString);
    refuseReservations = true;
    var reply = call(root, plan.path("token").asText());
    assertEquals(409, reply.statusCode(), reply::body);
    assertNothingDeleted(List.of(root), List.of(template, constraint));
    assertTrue(reservations.isEmpty());
  }

  // The stand-in artifact server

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
    if (path.equals("/value-constraints/deletion-reservations")) {
      JsonNode body = JsonMapper.STRICT_MAPPER.readTree(exchange.getRequestBody());
      String operation = body.path("operation").asText();
      if (body.path("release").asBoolean()) {
        releaseRequests.add(body);
        reservations.remove(operation);
      } else {
        reservations.add(operation);
        if (refuseReservations) {
          respond(exchange, 409, null);
          return;
        }
      }
      respond(exchange, 204, null);
      return;
    }
    if (path.equals(REFERENCES_PATH)) {
      if (!reservations.isEmpty()) checksUnderReservation++;
      answerReferences(exchange);
      return;
    }
    String id = config.getLinkedDataUtil().resolveResourceId(
        CedarResourceType.forPrefix(path.split("/")[1]), path.substring(path.indexOf('/', 1) + 1));
    if (exchange.getRequestMethod().equals("DELETE")) {
      // Record even refused and duplicate attempts. The store still handles every request.
      if (!priorDeletionJobs.contains(id)) deleteRequests.add(id);
      Stored stored = documents.get(id);
      if (stored == null || !stored.etag().equals(exchange.getRequestHeaders().getFirst("If-Match"))) {
        respond(exchange, stored == null ? 404 : 412, null);
        return;
      }
      // Like the real artifact server, refuse to delete a revision that a stored artifact still references.
      if (id.equals(refusedDeleteId) || remainingReferrers(id).findAny().isPresent()) {
        respond(exchange, 409, null);
        return;
      }
      // JDK 17 HttpServer completes a 204 as soon as headers are sent. Drain even an empty
      // DELETE first so it sees EOF and keeps the connection usable for the release POST.
      exchange.getRequestBody().close();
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

  /** The referrers of a value constraint that are still stored. */
  private static java.util.stream.Stream<String> remainingReferrers(String constraint) {
    return referrers.getOrDefault(constraint, Set.of()).stream().filter(documents::containsKey);
  }

  /**
   * Answers the reference question: a JSON array of value-constraint request identifiers, answered with an
   * object that maps each full identifier to the full identifiers of its stored referrers.
   */
  private static void answerReferences(HttpExchange exchange) throws IOException {
    if (!exchange.getRequestMethod().equals("POST")) { respond(exchange, 405, null); return; }
    JsonNode request = JsonMapper.STRICT_MAPPER.readTree(exchange.getRequestBody());
    List<String> selectors = new ArrayList<>();
    if (request != null) request.forEach(s -> selectors.add(s.isTextual() ? s.asText() : s.toString()));
    referenceQuestions.add(selectors);
    // An assertion here would fail on the server's thread, unseen; a question in another form is refused,
    // and the test that sent it sees the inventory refused.
    if (request == null || !request.isArray() || selectors.isEmpty()) { respondRaw(exchange, 400, "{}"); return; }
    var references = JsonMapper.STRICT_MAPPER.createObjectNode();
    String last = null;
    for (String selector : selectors) {
      String constraintId = config.getLinkedDataUtil().resolveResourceId(CedarResourceType.VALUE_CONSTRAINT, selector);
      var array = references.putArray(constraintId);
      remainingReferrers(constraintId).forEach(array::add);
      last = constraintId;
    }
    switch (answer) {
      case COMPLETE -> respondRaw(exchange, 200, references.toString());
      case FAILED -> respondRaw(exchange, 500, "{}");
      case EMPTY_BODY -> respondRaw(exchange, 200, "");
      case UNREADABLE -> respondRaw(exchange, 200, "{\"truncated\": [");
      case EMPTY_OBJECT -> respondRaw(exchange, 200, "{}");
      case PARTIAL -> {
        if (last != null) references.remove(last);
        respondRaw(exchange, 200, references.toString());
      }
      case NOT_AN_OBJECT -> respondRaw(exchange, 200, JsonMapper.STRICT_MAPPER.createArrayNode().toString());
      case NOT_A_LIST -> {
        var shaped = JsonMapper.STRICT_MAPPER.createObjectNode();
        references.fieldNames().forEachRemaining(name -> shaped.put(name, "none"));
        respondRaw(exchange, 200, shaped.toString());
      }
      case NULL_REFERRER -> {
        references.fields().forEachRemaining(e -> ((com.fasterxml.jackson.databind.node.ArrayNode) e.getValue()).addNull());
        respondRaw(exchange, 200, references.toString());
      }
      case NON_TEXT_REFERRER -> {
        references.fields().forEachRemaining(e -> ((com.fasterxml.jackson.databind.node.ArrayNode) e.getValue()).add(7));
        respondRaw(exchange, 200, references.toString());
      }
    }
  }

  private static void respond(HttpExchange exchange, int status, Stored stored) throws IOException {
    if (stored != null) exchange.getResponseHeaders().set("ETag", stored.etag());
    respondRaw(exchange, status, stored == null ? "{}" : stored.body().toString());
  }

  private static void respondRaw(HttpExchange exchange, int status, String body) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(status, status == 204 || bytes.length == 0 ? -1 : bytes.length);
    if (status != 204 && bytes.length > 0) exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
