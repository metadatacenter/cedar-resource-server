package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.SiblingNameConflictException;
import org.metadatacenter.server.neo4j.NodeLabel;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Callable;

/**
 * Endpoint tests for the folder resource against an in-process Neo4j. Authentication is served
 * by the in-memory user service; the graph is seeded with the global objects and test users, so
 * the folder and permission checks below run against the real Cypher layer. Indexing is a no-op,
 * since these tests run without OpenSearch.
 */
@Tag("integration")
public class FoldersResourceTest {

  static {
    // Must run before the test support boots the server, which reads the Neo4j env vars.
    // OS-assigned server ports, so the test instance never collides with a running dev server.
    // Redis is redirected to a dead port as well: queue writes are best-effort, and this
    // enforces that no endpoint under test ever depends on a live Redis
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0",
        "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1",
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1",
        "CEDAR_OPENSEARCH_REST_PORT", "1"));
  }

  public static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  private static String authHeaderUser1;
  private static String authHeaderUser2;
  private static String homeFolderId;
  private static String homeFolderPath;
  private static String user1Id;
  private static String user2Id;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE);
    CedarConfig cedarConfig = CedarConfig.getInstance(environment);

    TestAuthUtil.installInMemoryUserService(cedarConfig);
    authHeaderUser1 = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    authHeaderUser2 = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    user1Id = TestAuthUtil.getTestUser1(cedarConfig).getId();
    user2Id = TestAuthUtil.getTestUser2(cedarConfig).getId();

    EmbeddedCedarNeo4j.seed(cedarConfig);

    CedarRequestContext adminContext = CedarRequestContextFactory.fromUser(TestAuthUtil.getAdminUser(cedarConfig));
    var adminSession = CedarDataServices.getInstance().getAdminServiceSession(adminContext);
    adminSession.backfillFolderParentIds();
    adminSession.createUniqueConstraint(NodeLabel.FOLDER,
        List.of(NodeProperty.PARENT_FOLDER_ID, NodeProperty.NAME_LOWER));
    adminSession.createUniqueConstraint(NodeLabel.CATEGORY,
        List.of(NodeProperty.PARENT_CATEGORY_ID, NodeProperty.NAME_LOWER));

    // These tests run without OpenSearch: indexing becomes a no-op, the search-permission service
    // is unstarted (outbox only), and the searching service is never exercised by the folder endpoints
    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        ClassScopedSearchPermissionServices.open(cedarConfig));

    CedarRequestContext user1Context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    var folderSession = CedarDataServices.getInstance().getFolderServiceSession(user1Context);
    var homeFolder = folderSession.findHomeFolderOf();
    folderSession.addPathAndParentId(homeFolder);
    homeFolderId = homeFolder.getId();
    homeFolderPath = homeFolder.getPath();
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
  }

  private HttpResponse<String> request(String method, String path, String body, String authHeader) throws Exception {
    return request(method, path, body, authHeader, null);
  }

  private HttpResponse<String> request(String method, String path, String body, String authHeader,
                                       String ifMatch) throws Exception {
    String contentType = "PATCH".equals(method) && !path.endsWith("/permissions")
        ? "application/merge-patch+json" : "application/json";
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Content-Type", contentType);
    if (authHeader != null) {
      builder.header("Authorization", authHeader);
    }
    if (ifMatch != null) {
      builder.header("If-Match", ifMatch);
    }
    if (body == null) {
      builder.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      builder.method(method, HttpRequest.BodyPublishers.ofString(body));
    }
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String encode(String id) {
    return URLEncoder.encode(id, StandardCharsets.UTF_8);
  }

  @Test
  public void jsonWritesRefuseAnUnrelatedMediaType() throws Exception {
    HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/folders"))
        .header("Authorization", authHeaderUser1).header("Content-Type", "text/plain")
        .POST(HttpRequest.BodyPublishers.ofString("{}")) .build(), HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(415, response.statusCode(), response.body());
  }

  @Test
  public void displayNameFallsBackOnlyToFirstAndLastName() {
    FolderServerUser user = new FolderServerUser();
    user.setEmail("private@example.org");
    Assertions.assertEquals("", UsersResource.displayNameOf(user));
    user.setFirstName("Ann");
    user.setLastName("Author");
    user.setName("  ");
    Assertions.assertEquals("Ann Author", UsersResource.displayNameOf(user));
    user.setName("Ann A.");
    Assertions.assertEquals("Ann A.", UsersResource.displayNameOf(user));
  }

  @Test
  public void ordinaryUserCanReadOnlyAnotherUsersDisplayName() throws Exception {
    String path = "/users/" + user2Id.substring(user2Id.lastIndexOf('/') + 1) + "/display-name";
    Assertions.assertEquals(401, request("GET", path, null, null).statusCode());
    HttpResponse<String> response = request("GET", path, null, authHeaderUser1);
    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode result = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals(2, result.size(), response.body());
    Assertions.assertEquals(user2Id, result.path("@id").asText());
    Assertions.assertFalse(result.path("schema:name").asText().isBlank());
    HttpResponse<String> missing = request("GET", "/users/00000000-0000-4000-8000-000000000123/display-name",
        null, authHeaderUser1);
    Assertions.assertEquals(204, missing.statusCode(), missing.body());
    Assertions.assertEquals("", missing.body());
    for (String bad : List.of("invalid", "1-2-3-4-5", "me")) {
      HttpResponse<String> malformed = request("GET", "/users/" + bad + "/display-name", null, authHeaderUser1);
      JsonNode error = assertRefusal(malformed, 400, "invalidData", null, null);
      Assertions.assertEquals("Invalid user UUID", error.path("message").asText(), malformed.body());
    }
  }

  @Test
  public void usersUseBoundedStablePages() throws Exception {
    HttpResponse<String> response = request("GET", "/users?limit=1", null, authHeaderUser1);
    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode first = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals(1, first.path("users").size());
    Assertions.assertTrue(first.path("totalCount").asInt() > 1);
    Assertions.assertEquals(1, first.path("request").path("limit").asInt());
    String next = URI.create(first.path("paging").path("next").asText()).getRawQuery();
    JsonNode second = JsonMapper.STRICT_MAPPER.readTree(request("GET", "/users?" + next, null, authHeaderUser1).body());
    Assertions.assertNotEquals(first.path("users").get(0).path("@id"), second.path("users").get(0).path("@id"));
    Assertions.assertEquals(1, second.path("currentOffset").asInt());
    JsonNode beyond = JsonMapper.STRICT_MAPPER.readTree(request("GET", "/users?offset=2147483647", null, authHeaderUser1).body());
    Assertions.assertEquals(0, beyond.path("users").size());
    for (String query : java.util.List.of("limit=0", "limit=501", "offset=-1", "page=2", "page_size=2")) {
      Assertions.assertEquals(400, request("GET", "/users?" + query, null, authHeaderUser1).statusCode(), query);
    }
  }

  @Test
  public void usersAreFoundByPartOfTheirNameWhateverItsCase() throws Exception {
    JsonNode all = JsonMapper.STRICT_MAPPER.readTree(request("GET", "/users", null, authHeaderUser1).body());
    JsonNode user2 = null;
    for (JsonNode user : all.path("users")) {
      if (user2Id.equals(user.path("@id").asText())) {
        user2 = user;
      }
    }
    Assertions.assertNotNull(user2, all.toString());
    String name = user2.path("firstName").asText() + " " + user2.path("lastName").asText();
    JsonNode found = JsonMapper.STRICT_MAPPER.readTree(
        request("GET", "/users?q=" + encode(name.toUpperCase(java.util.Locale.ROOT)), null, authHeaderUser1).body());
    Assertions.assertEquals(1, found.path("totalCount").asInt(), found.toString());
    // A match is described exactly as the listing describes it.
    Assertions.assertEquals(user2, found.path("users").get(0));

    JsonNode none = JsonMapper.STRICT_MAPPER.readTree(
        request("GET", "/users?q=" + encode("no such ' \" \\ % person"), null, authHeaderUser1).body());
    Assertions.assertEquals(0, none.path("totalCount").asInt(), none.toString());
    Assertions.assertEquals(0, none.path("users").size());

    // A blank text is no search.
    Assertions.assertEquals(all.path("users"), JsonMapper.STRICT_MAPPER.readTree(
        request("GET", "/users?q=%20", null, authHeaderUser1).body()).path("users"));
    Assertions.assertEquals(400, request("GET", "/users?q=a&limit=0", null, authHeaderUser1).statusCode());
    Assertions.assertEquals(401, request("GET", "/users?q=a", null, null).statusCode());
  }

  @Test
  public void neitherTheUserListingNorASearchReturnsAnEmailAddress() throws Exception {
    for (String path : List.of("/users", "/users?q=e")) {
      String body = request("GET", path, null, authHeaderUser1).body();
      JsonNode users = JsonMapper.STRICT_MAPPER.readTree(body).path("users");
      Assertions.assertTrue(users.size() > 0, body);
      for (JsonNode user : users) {
        Assertions.assertFalse(user.has("email"), user.toString());
        Assertions.assertTrue(user.has("@id") && user.has("schema:name"), user.toString());
      }
    }
  }

  @Test
  public void aUserSearchCarriesItsTextToEveryPageAndOrdersByName() throws Exception {
    List<String> names = new ArrayList<>();
    String query = "q=e&limit=1";
    int total = -1;
    while (query != null) {
      JsonNode page = JsonMapper.STRICT_MAPPER.readTree(request("GET", "/users?" + query, null, authHeaderUser1).body());
      total = page.path("totalCount").asInt();
      names.add(page.path("users").get(0).path("schema:name").asText().toLowerCase(java.util.Locale.ROOT));
      JsonNode next = page.path("paging").path("next");
      query = next.isTextual() ? URI.create(next.asText()).getRawQuery() : null;
    }
    Assertions.assertTrue(total > 1, "the seeded users must give the search more than one page");
    Assertions.assertEquals(total, names.size());
    Assertions.assertEquals(names.stream().sorted().toList(), names);
  }

  /**
   * Also the regression guard for provenance-name degradation. Reading a folder decorates it with
   * the creator's, owner's and last-updater's display names, which UserSummaryCache resolves by
   * calling the user server. No user server runs here, so no summary can be resolved — and this
   * request must still succeed, serving the folder without those names. It previously answered 500:
   * Guava's cache reports "loader returned null" with an unchecked exception, which escaped
   * UserSummaryCache.getUser and reached the generic exception mapper. In production the same fault
   * turned every read of a resource whose owner could not be resolved — a user server blip, a
   * deleted account — into a 500.
   */
  @Test
  public void homeFolderIsServedToItsOwner() throws Exception {
    HttpResponse<String> response = request("GET", "/folders/" + encode(homeFolderId), null, authHeaderUser1);
    Assertions.assertEquals(200, response.statusCode());
    JsonNode folder = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertTrue(folder.get("isUserHome").asBoolean());
    // The unresolvable display names are omitted rather than failing the read.
    Assertions.assertTrue(folder.path("ownedByUserName").isMissingNode() || folder.path("ownedByUserName").isNull(),
        "expected no provenance display name when the user summary cannot be resolved: " + response.body());
  }

  @Test
  public void homeFolderIsHiddenFromOtherUsers() throws Exception {
    HttpResponse<String> response = request("GET", "/folders/" + encode(homeFolderId), null, authHeaderUser2);
    // The requester is authenticated but denied by the folder's ACL: forbidden, not unauthorized
    Assertions.assertEquals(403, response.statusCode());
    Assertions.assertTrue(response.body().contains("You do not have the required capability on the folder"));
  }

  @Test
  public void unauthenticatedRequestIsRejected() throws Exception {
    HttpResponse<String> response = request("GET", "/folders/" + encode(homeFolderId), null, null);
    Assertions.assertEquals(401, response.statusCode());
  }

  @Test
  public void concurrentCaseVariantsCannotCreateDuplicateFolderOrCategorySiblings() throws Exception {
    CedarConfig cedarConfig = CedarConfig.getInstance(
        CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    CedarRequestContext userContext = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));

    String folderStem = "Sibling Constraint Folder " + UUID.randomUUID();
    var folderSession = CedarDataServices.getInstance().getFolderServiceSession(userContext);
    assertOneSuccessAndOneSiblingConflict(
        () -> folderSession.createFolderAsChildOfId(folder(folderStem),
            org.metadatacenter.id.CedarFolderId.build(homeFolderId), newFolderId()),
        () -> folderSession.createFolderAsChildOfId(folder(folderStem.toUpperCase()),
            org.metadatacenter.id.CedarFolderId.build(homeFolderId), newFolderId()));

    var categorySession = CedarDataServices.getInstance().getCategoryServiceSession(userContext);
    FolderServerCategory root = categorySession.getRootCategory();
    String categoryStem = "Sibling Constraint Category " + UUID.randomUUID();
    assertOneSuccessAndOneSiblingConflict(
        () -> categorySession.createCategory(root.getResourceId(), categoryStem, "first", ""),
        () -> categorySession.createCategory(root.getResourceId(), categoryStem.toUpperCase(), "second", ""));
  }

  private static FolderServerFolder folder(String name) {
    FolderServerFolder folder = new FolderServerFolder();
    folder.setName(name);
    folder.setDescription("concurrent sibling-name constraint test");
    return folder;
  }

  private static org.metadatacenter.id.CedarFolderId newFolderId() {
    return org.metadatacenter.id.CedarFolderId.build(
        "https://repo.metadatacenter.org/folders/" + UUID.randomUUID());
  }

  private static void assertOneSuccessAndOneSiblingConflict(Callable<?> first, Callable<?> second)
      throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(2);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try {
      Future<?> a = executor.submit(gated(first, ready, start));
      Future<?> b = executor.submit(gated(second, ready, start));
      Assertions.assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
      start.countDown();

      int successes = 0;
      int conflicts = 0;
      for (Future<?> future : List.of(a, b)) {
        try {
          Assertions.assertNotNull(future.get());
          successes++;
        } catch (ExecutionException e) {
          if (e.getCause() instanceof SiblingNameConflictException) {
            conflicts++;
          } else {
            throw e;
          }
        }
      }
      Assertions.assertEquals(1, successes);
      Assertions.assertEquals(1, conflicts);
    } finally {
      executor.shutdownNow();
    }
  }

  private static Callable<Object> gated(Callable<?> operation, CountDownLatch ready,
                                        CountDownLatch start) {
    return () -> {
      ready.countDown();
      start.await();
      return operation.call();
    };
  }

  /**
   * A folder write accepts the properties its command declares: the parent, the name and the
   * description on create, and the schema.org name and description on update. Anything else was
   * read past in silence, so a create naming "parentFolderId" was answered as though no parent had
   * been given, and an update carrying the folder document it had just read renamed the folder and
   * dropped the rest.
   */
  @Test
  public void aFolderWriteRefusesPropertiesItDoesNotAccept() throws Exception {
    HttpResponse<String> misspelledParent = request("POST", "/folders",
        "{\"parentFolderId\": \"" + homeFolderId + "\", \"schema:name\": \"Closed Contract Folder\", "
            + "\"schema:description\": \"a folder for the closed body test\"}",
        authHeaderUser1);
    Assertions.assertEquals(400, misspelledParent.statusCode(), misspelledParent.body());
    Assertions.assertTrue(misspelledParent.body().contains("parentFolderId"), misspelledParent.body());

    HttpResponse<String> created = request("POST", "/folders",
        "{\"folderId\": \"" + homeFolderId + "\", \"schema:name\": \"Closed Contract Folder\", "
            + "\"schema:description\": \"a folder for the closed body test\"}",
        authHeaderUser1);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    String folderId = JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText();

    HttpResponse<String> read = request("GET", "/folders/" + encode(folderId), null, authHeaderUser1);
    Assertions.assertEquals(200, read.statusCode(), read.body());

    HttpResponse<String> echoed = request("PUT", "/folders/" + encode(folderId), read.body(),
        authHeaderUser1, "\"1\"");
    Assertions.assertEquals(400, echoed.statusCode(), "PUT of the folder document: " + echoed.body());

    HttpResponse<String> after = request("GET", "/folders/" + encode(folderId), null, authHeaderUser1);
    Assertions.assertEquals("Closed Contract Folder",
        JsonMapper.STRICT_MAPPER.readTree(after.body()).get("schema:name").asText(),
        "a refused write must leave the folder alone");

    request("DELETE", "/folders/" + encode(folderId), null, authHeaderUser1, "\"1\"");
  }

  /** The graph can not index a very long name, and answered one with a 500. */
  @Test
  public void aFolderNameTooLongToStoreIsRefused() throws Exception {
    String longest = "n".repeat(1000);
    HttpResponse<String> created = request("POST", "/folders", "{\"folderId\": \"" + homeFolderId
        + "\", \"schema:name\": \"" + longest + "\", \"schema:description\": \"\"}", authHeaderUser1);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    String path = "/folders/" + encode(JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText());

    String named = "\"schema:name\": \"" + longest + "n\", \"schema:description\": \"\"";
    for (HttpResponse<String> refused : java.util.List.of(
        request("POST", "/folders", "{\"folderId\": \"" + homeFolderId + "\", " + named + "}", authHeaderUser1),
        request("PUT", path, "{" + named + "}", authHeaderUser1, "\"1\""))) {
      Assertions.assertEquals(400, refused.statusCode(), refused.body());
      Assertions.assertEquals(1000, JsonMapper.STRICT_MAPPER.readTree(refused.body())
          .path("parameters").path("maximumLength").asInt(), refused.body());
    }
    HttpResponse<String> after = request("GET", path, null, authHeaderUser1);
    Assertions.assertEquals(longest, JsonMapper.STRICT_MAPPER.readTree(after.body()).get("schema:name").asText());
    Assertions.assertEquals(204, request("DELETE", path, null, authHeaderUser1, "\"1\"").statusCode());
  }

  @Test
  public void recursiveDeletionInventoriesAllFoldersAndRequiresCurrentConfirmation() throws Exception {
    String root = createRecursiveTestFolder(homeFolderId);
    String child = createRecursiveTestFolder(root);
    String grandchild = createRecursiveTestFolder(child);
    String url = "/folders/" + encode(root) + "/deletion";
    HttpResponse<String> preview = request("GET", url, null, authHeaderUser1);
    Assertions.assertEquals(200, preview.statusCode(), preview.body());
    JsonNode plan = JsonMapper.STRICT_MAPPER.readTree(preview.body());
    Assertions.assertTrue(plan.get("allowed").asBoolean(), preview.body());
    Assertions.assertEquals(3, plan.at("/counts/folder").asInt());
    Assertions.assertEquals(3, plan.get("items").size());
    String added = createRecursiveTestFolder(root);
    HttpResponse<String> changed = request("POST", url,
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("token", plan.get("token").asText())), authHeaderUser1);
    JsonNode outcome = assertRefusal(changed, 409, null, null, FOLDER_CHANGED).at("/objects/outcome");
    Assertions.assertEquals("changed", outcome.path("status").asText(), changed.body());
    Assertions.assertEquals("FOLDER_DELETE_CHANGED", outcome.path("code").asText(), changed.body());
    Assertions.assertEquals(FOLDER_CHANGED, outcome.path("message").asText(), changed.body());
    Assertions.assertEquals(Map.of("folder", 0, "template", 0, "element", 0, "field", 0, "instance", 0),
        JsonMapper.STRICT_MAPPER.convertValue(outcome.path("deleted"), Map.class), changed.body());
    Assertions.assertEquals(4, outcome.path("remaining").asInt(), changed.body());
    Assertions.assertEquals(200, request("GET", "/folders/" + encode(grandchild), null, authHeaderUser1).statusCode());
    JsonNode fresh = JsonMapper.STRICT_MAPPER.readTree(request("GET", url, null, authHeaderUser1).body());
    Assertions.assertEquals(4, fresh.at("/counts/folder").asInt());
    HttpResponse<String> deleted = request("POST", url,
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("token", fresh.get("token").asText())), authHeaderUser1);
    Assertions.assertEquals(200, deleted.statusCode(), deleted.body());
    Assertions.assertEquals("completed", JsonMapper.STRICT_MAPPER.readTree(deleted.body()).get("status").asText(), deleted.body());
    for (String id : List.of(root, child, grandchild, added))
      Assertions.assertEquals(404, request("GET", "/folders/" + encode(id), null, authHeaderUser1).statusCode());
  }

  @Test
  public void recursiveDeletionRefusesHomesAndUnauthorizedInventories() throws Exception {
    String root = createRecursiveTestFolder(homeFolderId);
    assertRefusal(request("GET", "/folders/" + encode(root) + "/deletion", null, authHeaderUser2),
        403, "noReadAccessToFolder", null, null);
    String endpoint = "/folders/" + encode(homeFolderId) + "/deletion";
    assertRefusal(request("GET", endpoint, null, authHeaderUser1), 400, "folderCanNotBeDeleted", "userHomeFolder",
        PROTECTED_ROOT);
    assertRefusal(request("POST", endpoint, "{\"token\":\"" + "a".repeat(64) + "\"}", authHeaderUser1),
        400, "folderCanNotBeDeleted", "userHomeFolder", PROTECTED_ROOT);
    request("DELETE", "/folders/" + encode(root), null, authHeaderUser1, "\"1\"");
  }

  /**
   * Every refusal of a recursive deletion answers the shared error body, so a client reads one shape
   * whichever check refused it: the endpoint's own, the request assertions, or the framework's.
   */
  @Test
  public void recursiveDeletionRefusalsAnswerTheSharedErrorBody() throws Exception {
    String root = createRecursiveTestFolder(homeFolderId);
    String endpoint = "/folders/" + encode(root) + "/deletion";
    for (String body : List.of("{\"token\":\"not-a-token\"}", "{\"token\":null}", "{}",
        "{\"token\":\"" + "A".repeat(64) + "\"}"))
      assertRefusal(request("POST", endpoint, body, authHeaderUser1), 400, "invalidInput", null, INVALID_TOKEN);
    assertRefusal(request("POST", endpoint, "{\"token\":\"" + "a".repeat(64) + "\",\"force\":true}",
        authHeaderUser1), 400, "malformedJsonRequestBody", null, null);
    assertRefusal(request("POST", endpoint, "{\"token\":", authHeaderUser1), 400, "malformedJsonRequestBody", null,
        null);
    assertRefusal(CLIENT.send(HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + endpoint))
        .header("Authorization", authHeaderUser1).header("Content-Type", "text/plain")
        .POST(HttpRequest.BodyPublishers.ofString("a".repeat(64))).build(), HttpResponse.BodyHandlers.ofString()),
        415, null, null, null);
    assertRefusal(CLIENT.send(HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + endpoint))
        .header("Authorization", authHeaderUser1).header("Accept", "text/html").GET().build(),
        HttpResponse.BodyHandlers.ofString()), 406, null, null, null);
    assertRefusal(request("GET", endpoint, null, null), 401, "authorizationNotFound", null, null);
    CedarConfig config =
        CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    String missing = config.getLinkedDataUtil().buildNewLinkedDataId(org.metadatacenter.model.CedarResourceType.FOLDER);
    assertRefusal(request("GET", "/folders/" + encode(missing) + "/deletion", null, authHeaderUser1),
        404, "folderNotFound", null, null);
    CedarRequestContext user1 = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config));
    String top = CedarDataServices.getInstance().getFolderServiceSession(user1).findFolderByPath("/").getId();
    // The root is a system folder. Only an administrator can read it, and a caller who cannot read a folder is
    // refused before its protection is checked.
    assertRefusal(request("GET", "/folders/" + encode(top) + "/deletion", null,
        TestAuthUtil.getAdminUserAuthHeader(config)), 400, "folderCanNotBeDeleted", "systemFolder", PROTECTED_ROOT);
    Assertions.assertEquals(200, request("GET", "/folders/" + encode(root), null, authHeaderUser1).statusCode());
    request("DELETE", "/folders/" + encode(root), null, authHeaderUser1, "\"1\"");
  }

  /**
   * A home folder can never be deleted. Its owner is told why, as a rename or a recursive deletion of
   * it tells them; someone who cannot see it is refused as for any folder, and learns nothing about it.
   */
  @Test
  public void deletingAHomeFolderSaysWhyOnlyToSomeoneWhoCanSeeIt() throws Exception {
    HttpResponse<String> owner = request("DELETE", "/folders/" + encode(homeFolderId), null, authHeaderUser1, "\"1\"");
    Assertions.assertEquals(400, owner.statusCode(), owner.body());
    JsonNode refusal = JsonMapper.STRICT_MAPPER.readTree(owner.body());
    Assertions.assertEquals("folderCanNotBeDeleted", refusal.path("errorKey").asText(), owner.body());
    Assertions.assertEquals("userHomeFolder", refusal.path("errorReasonKey").asText(), owner.body());
    HttpResponse<String> stranger = request("DELETE", "/folders/" + encode(homeFolderId), null, authHeaderUser2, "\"1\"");
    Assertions.assertEquals(403, stranger.statusCode(), stranger.body());
    Assertions.assertFalse(stranger.body().contains("userHomeFolder"), stranger.body());
    Assertions.assertEquals(200, request("GET", "/folders/" + encode(homeFolderId), null, authHeaderUser1).statusCode());
  }

  @Test
  public void recursiveDeletionRequiresRootOwnershipEvenWithManagerAccess() throws Exception {
    String root = createRecursiveTestFolder(homeFolderId);
    String child = createRecursiveTestFolder(root);
    String path = "/folders/" + encode(root);
    String endpoint = path + "/deletion";
    for (String role : List.of("editor", "manager")) {
      String grants = JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("userPermissions",
          List.of(Map.of("user", Map.of("@id", user2Id), "role", role)), "groupPermissions", List.of()));
      var acl = request("GET", path + "/permissions", null, authHeaderUser1);
      Assertions.assertEquals(200, request("PUT", path + "/permissions", grants, authHeaderUser1,
          acl.headers().firstValue("ETag").orElseThrow()).statusCode());
      for (String method : List.of("GET", "POST")) {
        var denied = request(method, endpoint, method.equals("POST") ? "{\"token\":\"" + "a".repeat(64) + "\"}" : null, authHeaderUser2);
        assertRefusal(denied, 403, "folderCanNotBeDeleted", null, NOT_OWNER);
      }
    }
    var plan = JsonMapper.STRICT_MAPPER.readTree(request("GET", endpoint, null, authHeaderUser1).body());
    var acl = request("GET", path + "/permissions", null, authHeaderUser1);
    var transfer = request("PATCH", path + "/permissions",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("newOwnerId", user2Id)), authHeaderUser1,
        acl.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(200, transfer.statusCode(), transfer.body());
    acl = request("GET", path + "/permissions", null, authHeaderUser2);
    var grant = request("PUT", path + "/permissions", JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of(
        "userPermissions", List.of(Map.of("user", Map.of("@id", user1Id), "role", "manager")), "groupPermissions", List.of())),
        authHeaderUser2, acl.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(200, grant.statusCode(), grant.body());
    var denied = request("POST", endpoint, JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("token", plan.get("token").asText())), authHeaderUser1);
    assertRefusal(denied, 403, "folderCanNotBeDeleted", null, NOT_OWNER);
    Assertions.assertEquals(200, request("GET", "/folders/" + encode(child), null, authHeaderUser2).statusCode());
    // Owning the root is sufficient; the child remains owned by user 1.
    var fresh = JsonMapper.STRICT_MAPPER.readTree(request("GET", endpoint, null, authHeaderUser2).body());
    Assertions.assertTrue(fresh.get("allowed").asBoolean());
    var deleted = request("POST", endpoint, JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("token", fresh.get("token").asText())), authHeaderUser2);
    Assertions.assertEquals("completed", JsonMapper.STRICT_MAPPER.readTree(deleted.body()).get("status").asText(), deleted.body());
  }

  private static final String NOT_OWNER = "Only the owner of this folder can delete it and its contents.";
  private static final String PROTECTED_ROOT = "Home and system folders cannot be deleted.";
  private static final String INVALID_TOKEN = "A current deletion inventory token is required.";
  private static final String FOLDER_CHANGED = "The folder changed. Review a new inventory before deleting.";

  /**
   * Asserts the shared error body: both forms of the status, the error key and reason, and the message
   * when one is expected. A null key or reason is asserted absent. An expected message is a refusal of
   * the deletion endpoint's own, which no cache may keep. Returns the body.
   */
  private static JsonNode assertRefusal(HttpResponse<String> response, int status, String errorKey,
                                        String errorReasonKey, String message) throws Exception {
    Assertions.assertEquals(status, response.statusCode(), response.body());
    Assertions.assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"),
        response.headers().toString());
    JsonNode body = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals(status, body.path("statusCode").asInt(), response.body());
    Assertions.assertTrue(body.path("status").isTextual(), response.body());
    Assertions.assertFalse(body.has("code"), response.body());
    if (errorKey == null) {
      Assertions.assertTrue(body.path("errorKey").isNull() || body.path("errorKey").isMissingNode(), response.body());
    } else {
      Assertions.assertEquals(errorKey, body.path("errorKey").asText(), response.body());
    }
    if (errorReasonKey == null) {
      Assertions.assertTrue(body.path("errorReasonKey").isNull() || body.path("errorReasonKey").isMissingNode(),
          response.body());
    } else {
      Assertions.assertEquals(errorReasonKey, body.path("errorReasonKey").asText(), response.body());
    }
    if (message != null) {
      Assertions.assertEquals(message, body.path("message").asText(), response.body());
      Assertions.assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""), response.body());
    }
    return body;
  }

  private String createRecursiveTestFolder(String parent) throws Exception {
    HttpResponse<String> result = request("POST", "/folders",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("folderId", parent, "schema:name", "Recursive " + UUID.randomUUID(), "schema:description", "Recursive deletion test")), authHeaderUser1);
    Assertions.assertEquals(201, result.statusCode(), result.body());
    return JsonMapper.STRICT_MAPPER.readTree(result.body()).get("@id").asText();
  }

  @Test
  public void folderLifecycleCreateReadUpdateDelete() throws Exception {
    HttpResponse<String> created = request("POST", "/folders",
        "{\"folderId\": \"" + homeFolderId + "\", \"schema:name\": \"Integration Test Folder\", "
            + "\"schema:description\": \"Created by the folder integration test\"}",
        authHeaderUser1);
    Assertions.assertEquals(201, created.statusCode());
    Assertions.assertEquals("\"1\"", created.headers().firstValue("ETag").orElse(null));
    String folderId = JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText();

    HttpResponse<String> found = request("GET", "/folders/" + encode(folderId), null, authHeaderUser1);
    Assertions.assertEquals(200, found.statusCode());
    Assertions.assertEquals("\"1\"", found.headers().firstValue("ETag").orElse(null));
    Assertions.assertEquals("Integration Test Folder",
        JsonMapper.STRICT_MAPPER.readTree(found.body()).get("schema:name").asText());

    // Replacement uses the same name and description keys as creation.
    HttpResponse<String> missingPrecondition = request("PUT", "/folders/" + encode(folderId),
        "{\"schema:name\": \"Renamed Test Folder\", \"schema:description\": \"Updated description\"}",
        authHeaderUser1);
    Assertions.assertEquals(428, missingPrecondition.statusCode(), missingPrecondition.body());

    HttpResponse<String> updated = request("PUT", "/folders/" + encode(folderId),
        "{\"schema:name\": \"Renamed Test Folder\", \"schema:description\": \"Updated description\"}",
        authHeaderUser1, "\"1\"");
    Assertions.assertEquals(200, updated.statusCode());
    Assertions.assertEquals("\"2\"", updated.headers().firstValue("ETag").orElse(null));

    HttpResponse<String> staleUpdate = request("PUT", "/folders/" + encode(folderId),
        "{\"schema:name\": \"Stale Folder Name\", \"schema:description\": \"stale\"}",
        authHeaderUser1, "\"1\"");
    Assertions.assertEquals(412, staleUpdate.statusCode(), staleUpdate.body());

    HttpResponse<String> staleDelete = request("DELETE", "/folders/" + encode(folderId), null,
        authHeaderUser1, "\"1\"");
    Assertions.assertEquals(412, staleDelete.statusCode(), staleDelete.body());

    HttpResponse<String> deleted = request("DELETE", "/folders/" + encode(folderId), null,
        authHeaderUser1, "\"2\"");
    Assertions.assertEquals(204, deleted.statusCode());

    HttpResponse<String> gone = request("GET", "/folders/" + encode(folderId), null, authHeaderUser1);
    Assertions.assertEquals(404, gone.statusCode());

    String createWithIdBody = "{\"@id\":\"" + folderId
        + "\",\"schema:name\":\"Stale resurrection\",\"schema:description\":\"must fail\"}";
    for (String ifMatch : List.of("\"2\"", "*")) {
      HttpResponse<String> staleRecreate = request("PUT", "/folders/" + encode(folderId),
          createWithIdBody, authHeaderUser1, ifMatch);
      Assertions.assertEquals(412, staleRecreate.statusCode(), staleRecreate.body());
      HttpResponse<String> stillGone = request("GET", "/folders/" + encode(folderId), null, authHeaderUser1);
      Assertions.assertEquals(404, stillGone.statusCode());
    }
  }

  /**
   * A folder created at an identifier its caller chose, then the same request again, as after a lost
   * answer. The repeat answers 428, which a retrying caller reads as "this identifier is taken", where it
   * used to answer the 400 a malformed body gets. The folder stays as the first request created it, and
   * a malformed body for an identifier nothing holds is still refused with 400.
   */
  @Test
  public void aRepeatedCreateWithIdAnswers428AndChangesNothing() throws Exception {
    var linkedData = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE))
        .getLinkedDataUtil();
    String folderId = linkedData.buildNewLinkedDataId(org.metadatacenter.model.CedarResourceType.FOLDER);
    String name = "Chosen Identifier Folder " + UUID.randomUUID();
    String body = "{\"@id\":\"" + folderId + "\",\"folderId\":\"" + homeFolderId + "\",\"schema:name\":\"" + name
        + "\",\"schema:description\":\"Created at an identifier its caller chose\"}";

    HttpResponse<String> created = request("PUT", "/folders/" + encode(folderId), body, authHeaderUser1);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    Assertions.assertEquals(folderId, JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText());

    HttpResponse<String> repeated = request("PUT", "/folders/" + encode(folderId), body, authHeaderUser1);
    Assertions.assertEquals(428, repeated.statusCode(), repeated.body());

    HttpResponse<String> found = request("GET", "/folders/" + encode(folderId), null, authHeaderUser1);
    Assertions.assertEquals(200, found.statusCode(), found.body());
    Assertions.assertEquals("\"1\"", found.headers().firstValue("ETag").orElse(null), "the repeat changed the folder");
    Assertions.assertEquals(name, JsonMapper.STRICT_MAPPER.readTree(found.body()).get("schema:name").asText());

    String absentId = linkedData.buildNewLinkedDataId(org.metadatacenter.model.CedarResourceType.FOLDER);
    HttpResponse<String> malformed = request("PUT", "/folders/" + encode(absentId),
        "{\"@id\":\"" + absentId + "\",\"folderId\":\"" + homeFolderId + "\",\"schema:name\":\"Malformed\","
            + "\"schema:description\":\"refused\",\"parentFolderId\":\"" + homeFolderId + "\"}", authHeaderUser1);
    Assertions.assertEquals(400, malformed.statusCode(), malformed.body());
    Assertions.assertEquals(404, request("GET", "/folders/" + encode(absentId), null, authHeaderUser1).statusCode());

    Assertions.assertEquals(204, request("DELETE", "/folders/" + encode(folderId), null, authHeaderUser1, "\"1\"")
        .statusCode());
  }

  @Test
  public void concurrentFolderDeletesConvergeWithoutServerErrors() throws Exception {
    String name = "Concurrent Delete Folder " + UUID.randomUUID();
    HttpResponse<String> created = request("POST", "/folders",
        "{\"folderId\": \"" + homeFolderId + "\", \"schema:name\": \"" + name
            + "\", \"schema:description\": \"A sacrificial folder for repeated DELETE\"}",
        authHeaderUser1);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    String folderId = JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText();
    String path = "/folders/" + encode(folderId);
    String etag = created.headers().firstValue("ETag").orElseThrow();

    int count = 20;
    ExecutorService executor = Executors.newFixedThreadPool(count);
    CountDownLatch ready = new CountDownLatch(count);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Integer>> futures = new ArrayList<>(count);
    try {
      for (int i = 0; i < count; i++) {
        futures.add(executor.submit(() -> {
          ready.countDown();
          start.await();
          return request("DELETE", path, null, authHeaderUser1, etag).statusCode();
        }));
      }
      Assertions.assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
      start.countDown();
      List<Integer> statuses = new ArrayList<>(count);
      for (Future<Integer> future : futures) {
        statuses.add(future.get());
      }
      Assertions.assertEquals(1, statuses.stream().filter(status -> status == 204).count(), statuses::toString);
      Assertions.assertTrue(statuses.stream().allMatch(status -> status == 204 || status == 404 || status == 412),
          () -> "concurrent DELETE returned a non-convergent status: " + statuses);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void folderCanBeCreatedByParentPathWithoutFolderId() throws Exception {
    HttpResponse<String> created = request("POST", "/folders",
        "{\"path\": \"" + homeFolderPath + "\", \"schema:name\": \"Path Parent Test Folder\", "
            + "\"schema:description\": \"Created by parent path\"}",
        authHeaderUser1);
    Assertions.assertEquals(201, created.statusCode(), created.body());

    String folderId = JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText();
    HttpResponse<String> deleted = request("DELETE", "/folders/" + encode(folderId), null,
        authHeaderUser1, "\"1\"");
    Assertions.assertEquals(204, deleted.statusCode(), deleted.body());
  }

  @Test
  public void renameCommandUsesTheCallersFolderEtag() throws Exception {
    HttpResponse<String> created = request("POST", "/folders",
        "{\"folderId\": \"" + homeFolderId + "\", \"schema:name\": \"Command Rename Folder\", "
            + "\"schema:description\": \"ETag command test\"}", authHeaderUser1);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    String folderId = JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText();
    String commandBody = "{\"schema:name\":\"Command Renamed Folder\"}";

    HttpResponse<String> missing = request("PATCH", "/folders/" + encode(folderId), commandBody, authHeaderUser1);
    Assertions.assertEquals(428, missing.statusCode(), missing.body());

    HttpResponse<String> renamed = request("PATCH", "/folders/" + encode(folderId), commandBody,
        authHeaderUser1, "\"1\"");
    Assertions.assertEquals(200, renamed.statusCode(), renamed.body());

    HttpResponse<String> stale = request("PATCH", "/folders/" + encode(folderId),
        commandBody.replace("Command Renamed Folder", "Stale Command Name"), authHeaderUser1, "\"1\"");
    Assertions.assertEquals(412, stale.statusCode(), stale.body());

    HttpResponse<String> after = request("GET", "/folders/" + encode(folderId), null, authHeaderUser1);
    Assertions.assertEquals("Command Renamed Folder",
        JsonMapper.STRICT_MAPPER.readTree(after.body()).get("schema:name").asText());
    Assertions.assertEquals(204, request("DELETE", "/folders/" + encode(folderId), null,
        authHeaderUser1, "\"2\"").statusCode());
  }

  @Test
  public void folderPermissionsAreServedToTheOwner() throws Exception {
    HttpResponse<String> response = request("GET", "/folders/" + encode(homeFolderId) + "/permissions", null,
        authHeaderUser1);
    Assertions.assertEquals(200, response.statusCode());
    Assertions.assertTrue(response.body().contains("owner"));
  }

  @Test
  public void folderPermissionReplacementUsesETags() throws Exception {
    HttpResponse<String> created = request("POST", "/folders",
        "{\"path\": \"" + homeFolderPath + "\", \"schema:name\": \"Versioned ACL REST Folder\", "
            + "\"schema:description\": \"ETag test\"}", authHeaderUser1);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    String folderId = JsonMapper.STRICT_MAPPER.readTree(created.body()).get("@id").asText();
    String permissionsPath = "/folders/" + encode(folderId) + "/permissions";
    String body = "{\"owner\":{\"@id\":\"" + user1Id
        + "\"},\"userPermissions\":[],\"groupPermissions\":[]}";

    HttpResponse<String> initial = request("GET", permissionsPath, null, authHeaderUser1);
    Assertions.assertEquals(200, initial.statusCode(), initial.body());
    Assertions.assertEquals("\"1\"", initial.headers().firstValue("ETag").orElse(null));

    HttpResponse<String> missing = request("PUT", permissionsPath, body, authHeaderUser1);
    Assertions.assertEquals(428, missing.statusCode(), missing.body());

    HttpResponse<String> updated = request("PUT", permissionsPath, body, authHeaderUser1, "\"1\"");
    Assertions.assertEquals(200, updated.statusCode(), updated.body());
    Assertions.assertEquals("\"2\"", updated.headers().firstValue("ETag").orElse(null));

    HttpResponse<String> stale = request("PUT", permissionsPath, body, authHeaderUser1, "\"1\"");
    Assertions.assertEquals(412, stale.statusCode(), stale.body());

    HttpResponse<String> wildcard = request("PUT", permissionsPath, body, authHeaderUser1, "*");
    Assertions.assertEquals(200, wildcard.statusCode(), wildcard.body());
    Assertions.assertEquals("\"3\"", wildcard.headers().firstValue("ETag").orElse(null));
  }


  /**
   * A folder is created under a parent named either by its identifier or by its path, never both, and the path must
   * be in normalized form. Each refusal names what is wrong with its own error key, which the Workspace translates.
   */
  @Test
  public void folderCreationRefusalsNameWhatIsWrong() throws Exception {
    String name = "Refusal " + UUID.randomUUID();
    assertRefusal(request("POST", "/folders", json(Map.of("schema:name", name, "schema:description", "d")), authHeaderUser1),
        400, "parentFolderNotSpecified", null, null);
    assertRefusal(request("POST", "/folders", json(Map.of("folderId", homeFolderId, "path", homeFolderPath,
        "schema:name", name, "schema:description", "d")), authHeaderUser1), 400, "parentFolderSpecifiedTwice", null, null);
    assertRefusal(request("POST", "/folders", json(Map.of("path", homeFolderPath + "/", "schema:name", name,
        "schema:description", "d")), authHeaderUser1), 400, "pathNotNormalized", null, null);
    assertRefusal(request("POST", "/folders", json(Map.of("path", "/No/Such/Folder", "schema:name", name,
        "schema:description", "d")), authHeaderUser1), 400, "parentFolderNotFound", null, null);
    assertRefusal(request("POST", "/folders", json(Map.of("path", homeFolderPath, "schema:name", "a/b",
        "schema:description", "d")), authHeaderUser1), 400, "createInvalidFolderName", null, null);

    HttpResponse<String> byPath = request("POST", "/folders", json(Map.of("path", homeFolderPath, "schema:name", name,
        "schema:description", "Created under its parent's path")), authHeaderUser1);
    Assertions.assertEquals(201, byPath.statusCode(), byPath.body());
    String createdId = JsonMapper.STRICT_MAPPER.readTree(byPath.body()).get("@id").asText();
    JsonNode read = JsonMapper.STRICT_MAPPER.readTree(
        request("GET", "/folders/" + encode(createdId), null, authHeaderUser1).body());
    Assertions.assertEquals(homeFolderPath, read.path("parentPath").asText(), read.toString());
    assertRefusal(request("POST", "/folders", json(Map.of("path", homeFolderPath, "schema:name", name,
        "schema:description", "d")), authHeaderUser2), 403, "noWriteAccessToFolder", null, null);
  }

  @Test
  public void folderPutUsesOneRepresentationAndRefusesPartialReplacement() throws Exception {
    String chosen = chosenFolderId();
    String url = "/folders/" + encode(chosen);
    String name = "Replacement " + UUID.randomUUID();
    String body = json(Map.of("folderId", homeFolderId, "schema:name", name, "schema:description", "original"));
    HttpResponse<String> created = request("PUT", url, body, authHeaderUser1);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    Assertions.assertEquals(chosen, JsonMapper.STRICT_MAPPER.readTree(created.body()).path("@id").asText());
    String location = URI.create(created.headers().firstValue("Location").orElseThrow()).getRawPath();
    HttpResponse<String> located = request("GET", location, null, authHeaderUser1);
    Assertions.assertEquals(200, located.statusCode(), location + ": " + located.body());
    Assertions.assertEquals(chosen, JsonMapper.STRICT_MAPPER.readTree(located.body()).path("@id").asText());
    for (String invalid : List.of("{}", "[]", "null", json(Map.of("schema:name", "partial")),
        json(Map.of("schema:description", "partial")), json(Map.of("schema:name", 42, "schema:description", "d")),
        json(Map.of("name", name, "description", "legacy")))) {
      Assertions.assertEquals(400, request("PUT", url, invalid, authHeaderUser1, "\"1\"").statusCode(), invalid);
    }
    HttpResponse<String> unchanged = request("GET", url, null, authHeaderUser1);
    Assertions.assertEquals("\"1\"", unchanged.headers().firstValue("ETag").orElseThrow());
    String otherId = chosenFolderId();
    assertRefusal(request("PUT", url, json(Map.of("@id", otherId, "schema:name", name, "schema:description", "d")),
        authHeaderUser1, "\"1\""), 400, "invalidData", null, null);
    String otherParent = createRecursiveTestFolder(homeFolderId);
    Assertions.assertEquals(400, request("PUT", url,
        json(Map.of("folderId", otherParent, "schema:name", name, "schema:description", "d")),
        authHeaderUser1, "\"1\"").statusCode());
    HttpResponse<String> replaced = request("PUT", url,
        json(Map.of("folderId", homeFolderId, "schema:name", name + " replaced", "schema:description", "")),
        authHeaderUser1, "\"1\"");
    Assertions.assertEquals(200, replaced.statusCode(), replaced.body());
    JsonNode result = JsonMapper.STRICT_MAPPER.readTree(replaced.body());
    Assertions.assertEquals(name + " replaced", result.path("schema:name").asText());
    Assertions.assertEquals("", result.path("schema:description").asText());
    Assertions.assertEquals(412, request("PUT", url, body, authHeaderUser1, "\"1\"").statusCode());
  }

  @Test
  public void folderPatchDistinguishesMissingNullAndEmptyDescriptions() throws Exception {
    String id = createRecursiveTestFolder(homeFolderId);
    String url = "/folders/" + encode(id);
    for (String description : List.of("\"\"", "\"restored\"", "null")) {
      String etag = request("GET", url, null, authHeaderUser1).headers().firstValue("ETag").orElseThrow();
      HttpResponse<String> result = request("PATCH", url,
          "{\"schema:description\":" + description + "}", authHeaderUser1, etag);
      Assertions.assertEquals(200, result.statusCode(), result.body());
      JsonNode stored = JsonMapper.STRICT_MAPPER.readTree(request("GET", url, null, authHeaderUser1).body());
      if (description.equals("null")) {
        Assertions.assertTrue(stored.path("schema:description").isMissingNode()
            || stored.path("schema:description").isNull(), stored.toString());
      } else {
        Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(description).asText(),
            stored.path("schema:description").asText());
      }
      Assertions.assertEquals(412, request("PATCH", url, "{\"schema:description\":\"stale\"}",
          authHeaderUser1, etag).statusCode());
    }
    String etag = request("GET", url, null, authHeaderUser1).headers().firstValue("ETag").orElseThrow();
    HttpResponse<String> renamed = request("PATCH", url,
        json(Map.of("schema:name", "Cleared description " + UUID.randomUUID())), authHeaderUser1, etag);
    Assertions.assertEquals(200, renamed.statusCode(), renamed.body());
    Assertions.assertFalse(JsonMapper.STRICT_MAPPER.readTree(renamed.body()).hasNonNull("schema:description"));
  }

  @Test
  public void aFolderWithContentsIsNotDeleted() throws Exception {
    String parent = createRecursiveTestFolder(homeFolderId);
    createRecursiveTestFolder(parent);

    assertRefusal(request("DELETE", "/folders/" + encode(parent), null, authHeaderUser1, "\"1\""), 400,
        "folderCanNotBeDeleted", "nonEmptyFolder", null);
    Assertions.assertEquals(200, request("GET", "/folders/" + encode(parent), null, authHeaderUser1).statusCode());
  }

  /** A folder name holds the letters and punctuation of any language, and a refusal identifies the character. */
  @Test
  public void aFolderNameHoldsAnyWrittenCharacterButTheSeparator() throws Exception {
    String suffix = " " + UUID.randomUUID();
    for (String name : List.of("Café Study", "Phase 2: Dosing", "R&D (2026)", "Team’s notes", "Gyakorlás", "数据")) {
      HttpResponse<String> created = request("POST", "/folders", json(Map.of("folderId", homeFolderId,
          "schema:name", name + suffix, "schema:description", "d")), authHeaderUser1);
      Assertions.assertEquals(201, created.statusCode(), created.body());
      JsonNode folder = JsonMapper.STRICT_MAPPER.readTree(created.body());
      Assertions.assertEquals(name + suffix, folder.path("schema:name").asText());
      HttpResponse<String> renamed = request("PATCH", "/folders/" + encode(folder.path("@id").asText()),
          json(Map.of("schema:name", name + " – second" + suffix)), authHeaderUser1, "\"1\"");
      Assertions.assertEquals(200, renamed.statusCode(), renamed.body());
    }
    String existing = createRecursiveTestFolder(homeFolderId);
    HttpResponse<String> refusedCreate = request("POST", "/folders", json(Map.of("folderId", homeFolderId,
        "schema:name", "In/Out", "schema:description", "d")), authHeaderUser1);
    assertRefusal(refusedCreate, 400, "createInvalidFolderName", null, null);
    Assertions.assertEquals("/", JsonMapper.STRICT_MAPPER.readTree(refusedCreate.body()).at("/parameters/refusedCharacter").asText());
    HttpResponse<String> refusedRename = request("PATCH", "/folders/" + encode(existing),
        json(Map.of("schema:name", "In\tOut")), authHeaderUser1, "\"1\"");
    assertRefusal(refusedRename, 400, "updateInvalidFolderName", null, null);
    Assertions.assertEquals("\t", JsonMapper.STRICT_MAPPER.readTree(refusedRename.body()).at("/parameters/refusedCharacter").asText());
  }

  /**
   * A new folder is refused a name that any item beside it has, and a rename follows the same rule. The graph's own
   * constraint covers folders alone, so the item here is a template.
   */
  @Test
  public void aFolderIsNotRenamedToTheNameOfAnyItemBesideIt() throws Exception {
    String parent = createRecursiveTestFolder(homeFolderId);
    String folder = createRecursiveTestFolder(parent);
    String taken = "Taken " + UUID.randomUUID();
    createTemplateNode(parent, taken);

    assertRefusal(request("POST", "/folders", json(Map.of("folderId", parent, "schema:name", taken.toUpperCase(),
        "schema:description", "d")), authHeaderUser1), 409, "nodeAlreadyPresent", null, null);
    assertRefusal(request("PATCH", "/folders/" + encode(folder), json(Map.of("schema:name", taken.toUpperCase())),
        authHeaderUser1, "\"1\""), 409, "uniqueConstraintCollision", null, null);
    Assertions.assertEquals(200, request("PATCH", "/folders/" + encode(folder), json(Map.of("schema:name", "own name")),
        authHeaderUser1, "\"1\"").statusCode());
    Assertions.assertEquals(200, request("PATCH", "/folders/" + encode(folder), json(Map.of("schema:name", "Own Name")),
        authHeaderUser1, "\"2\"").statusCode(), "a folder may change the case of its own name");
  }

  /**
   * A folder's name and description change under its current ETag, through the folder route.
   * Each refusal names what is wrong, and a home folder keeps its name.
   */
  @Test
  public void folderUpdateRefusalsNameWhatIsWrong() throws Exception {
    String first = createRecursiveTestFolder(homeFolderId);
    String second = createRecursiveTestFolder(homeFolderId);
    String secondName = JsonMapper.STRICT_MAPPER.readTree(
        request("GET", "/folders/" + encode(second), null, authHeaderUser1).body()).get("schema:name").asText();

    assertRefusal(request("PATCH", "/folders/" + encode(first), json(Map.of("schema:name", "a/b",
        "schema:description", "d")), authHeaderUser1, "\"1\""), 400, "updateInvalidFolderName", null, null);
    assertRefusal(request("PATCH", "/folders/" + encode(first), json(Map.of("schema:name", " ")), authHeaderUser1, "\"1\""), 400, "missingNameAndDescription", null, null);
    assertRefusal(request("PATCH", "/folders/" + encode(first), json(Map.of("schema:name", secondName,
        "schema:description", "d")), authHeaderUser1, "\"1\""), 409, "uniqueConstraintCollision", null, null);
    String homeETag = request("GET", "/folders/" + encode(homeFolderId), null, authHeaderUser1).headers()
        .firstValue("ETag").orElseThrow();
    assertRefusal(request("PATCH", "/folders/" + encode(homeFolderId), json(Map.of("schema:name", "Renamed home",
        "schema:description", "d")), authHeaderUser1, homeETag), 400, "folderCanNotBeChanged", "userHomeFolder", null);

    String rename = json(Map.of("schema:name", "Renamed " + UUID.randomUUID()));
    Assertions.assertEquals(428, request("PATCH", "/folders/" + encode(first), rename, authHeaderUser1).statusCode());
    HttpResponse<String> renamed = request("PATCH", "/folders/" + encode(first), rename, authHeaderUser1, "\"1\"");
    Assertions.assertEquals(200, renamed.statusCode(), renamed.body());
    Assertions.assertEquals("\"2\"", renamed.headers().firstValue("ETag").orElse(null));
  }

  private static void createTemplateNode(String parentId, String name) throws Exception {
    var template = new org.metadatacenter.model.folderserver.basic.FolderServerTemplate();
    template.setId("https://repo.metadatacenter.org/templates/" + UUID.randomUUID());
    template.setName(name);
    template.setDescription("d");
    template.setVersion("0.0.1");
    template.setPublicationStatus("bibo:draft");
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    var context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(
        CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE))));
    Assertions.assertNotNull(CedarDataServices.getInstance().getFolderServiceSession(context)
        .createResourceAsChildOfId(template, org.metadatacenter.id.CedarFolderId.build(parentId)));
  }

  /** A new identifier in this deployment's folder namespace. */
  private static String chosenFolderId() {
    return homeFolderId.substring(0, homeFolderId.lastIndexOf('/') + 1) + UUID.randomUUID();
  }

  private static String json(Map<String, ?> fields) throws Exception {
    return JsonMapper.STRICT_MAPPER.writeValueAsString(fields);
  }
}
