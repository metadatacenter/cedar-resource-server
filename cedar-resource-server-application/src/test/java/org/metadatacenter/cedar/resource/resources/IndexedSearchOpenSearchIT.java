package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.apache.http.HttpHost;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.server.security.model.auth.CedarNodeMaterializedPermissions;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;
import org.opensearch.action.admin.indices.delete.DeleteIndexRequest;
import org.opensearch.action.admin.indices.refresh.RefreshRequest;
import org.opensearch.action.index.IndexRequest;
import org.opensearch.client.RequestOptions;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;
import org.opensearch.client.indices.CreateIndexRequest;
import org.opensearch.common.xcontent.XContentType;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The indexed half of the resource-server search contract, executed against OpenSearch. Ordinary
 * resource tests deliberately inject a no-op index; this profile-only test proves that the HTTP
 * routes retain the permission filter and that a deep continuation survives real index semantics.
 */
@Tag("integration")
public class IndexedSearchOpenSearchIT {

  private static final String OPENSEARCH_HOST =
      System.getenv().getOrDefault("CEDAR_OPENSEARCH_HOST", "127.0.0.1");
  private static final String OPENSEARCH_PORT =
      System.getenv().getOrDefault("CEDAR_OPENSEARCH_REST_PORT", "9200");
  private static final String RUN = UUID.randomUUID().toString().toLowerCase();
  private static final String INDEX_NAME = "cedar-search-it-" + RUN;
  private static final String TERM = "wirepermissionprobe" + RUN.replace("-", "");
  private static final String WALK_TERM = "wirewalkprobe" + RUN.replace("-", "");
  private static final String PRIVATE_ID = templateId("private");
  private static final String SHARED_ID = templateId("shared");
  private static final Set<String> SEEDED_DOCUMENT_IDS = new HashSet<>();

  static {
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0",
        "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1",
        "CEDAR_OPENSEARCH_HOST", OPENSEARCH_HOST,
        "CEDAR_OPENSEARCH_REST_PORT", OPENSEARCH_PORT));
  }

  public static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class,
          ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient HTTP = HttpClient.newHttpClient();
  private static RestHighLevelClient openSearch;
  private static CedarConfig cedarConfig;
  private static String user1Auth;
  private static String user2Auth;
  private static boolean createdIndex;
  private static String categoryId;
  private static String otherCategoryId;

  @BeforeAll
  static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE);
    cedarConfig = CedarConfig.getInstance(environment);
    cedarConfig.getElasticsearchConfig().getIndexes().getSearchIndex().setName(INDEX_NAME);
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);

    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        ClassScopedSearchPermissionServices.open(cedarConfig));

    user1Auth = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    user2Auth = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    String user1Id = TestAuthUtil.getTestUser1(cedarConfig).getId();
    String user2Id = TestAuthUtil.getTestUser2(cedarConfig).getId();

    openSearch = new RestHighLevelClient(RestClient.builder(
        new HttpHost(OPENSEARCH_HOST, Integer.parseInt(OPENSEARCH_PORT), "http")));
    openSearch.indices().create(new CreateIndexRequest(INDEX_NAME)
        .mapping(testMapping(), XContentType.JSON), RequestOptions.DEFAULT);
    createdIndex = true;

    index(PRIVATE_ID, TERM + " private", List.of(readKey(user1Id)));
    index(SHARED_ID, TERM + " shared", List.of(readKey(user1Id), readKey(user2Id)));
    for (int i = 0; i < 5; i++) {
      index(templateId("walk-" + i), WALK_TERM + " " + i, List.of(readKey(user2Id)));
    }
    seedCategorySharingIntersection();
    refresh();
  }

  private static void seedCategorySharingIntersection() throws Exception {
    var context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(context);
    var root = categories.getRootCategory().getResourceId();
    categoryId = categories.createCategory(root, "Intersection " + RUN, "Search filter fixture", null).getId();
    otherCategoryId = categories.createCategory(root, "Outside " + RUN, "Search filter fixture", null).getId();
    for (String sharing : List.of("me", "everybody")) {
      for (int i = 0; i < 3; i++) {
        indexCategorized("category-" + sharing + "-" + i, "Match " + i, categoryId, sharing);
      }
      // Sort before every match: filtering an already paged answer cannot pass the page assertions.
      indexCategorized("outside-" + sharing, "AAA outside", otherCategoryId, sharing);
    }
    indexCategorized("category-unreadable", "AAA private", categoryId, "private");
  }

  private static void indexCategorized(String suffix, String name, String category, String sharing) throws Exception {
    String documentId = templateId(suffix);
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var reader = TestAuthUtil.getTestUser2(cedarConfig);
    List<String> users = sharing.equals("me") ? List.of(readKey(owner.getId()), readKey(reader.getId()))
        : List.of(readKey(owner.getId()));
    index(documentId, name, users);
    var context = CedarRequestContextFactory.fromUser(owner);
    var id = CedarTemplateId.build(templateIri(documentId));
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(context);
    org.junit.jupiter.api.Assertions.assertTrue(categories.attachCategoryToArtifact(
        org.metadatacenter.id.CedarCategoryId.build(category), id));
    var document = openSearch.get(new org.opensearch.action.get.GetRequest(INDEX_NAME, documentId),
        RequestOptions.DEFAULT).getSourceAsMap();
    document.put("categories", List.of(category));
    if (sharing.equals("everybody")) {
      var permissions = new ResourcePermissionsRequest();
      permissions.setOwner(new ResourcePermissionUser(owner.getId()));
      String everybody = CedarDataServices.getInstance().getGroupServiceSession(context)
          .findGroupByName(cedarConfig.getFolderStructureConfig().getEverybodyGroup().getName()).getId();
      permissions.getGroupPermissions().add(
          new org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroupPermissionPair(
              new org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroup(everybody),
              ResourceRole.VIEWER));
      assertFalse(CedarDataServices.getInstance().getResourcePermissionServiceSession(context)
          .updateResourcePermissions(id, permissions).isError());
      document.put("computedEverybodyPermission", "read");
    }
    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
  }

  static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> categorySharingQueries() {
    return java.util.stream.Stream.of("/search", "/search-deep").flatMap(route ->
        java.util.stream.Stream.of("me", "everybody").flatMap(sharing ->
            java.util.stream.Stream.of("", "&q=*").map(query ->
                org.junit.jupiter.params.provider.Arguments.of(route, sharing, query))));
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "{0}, shared-with-{1}, query={2}")
  @org.junit.jupiter.params.provider.MethodSource("categorySharingQueries")
  void categoryAndSharingIntersectBeforeSortingCountingAndPaging(String route, String sharing, String query)
      throws Exception {
    String path = route + "?category_id=" + enc(categoryId) + "&sharing=shared-with-" + sharing
        + "&resource_types=template&limit=1&sort=name" + query;
    List<String> expected = java.util.stream.IntStream.range(0, 3)
        .mapToObj(i -> templateIri(templateId("category-" + sharing + "-" + i))).toList();
    List<String> walked = new ArrayList<>();
    for (int offset = 0; offset < 3; offset++) {
      JsonNode page = get(path, user2Auth);
      assertEquals(3, page.path("totalCount").asInt(), page.toString());
      assertEquals(offset, page.path("currentOffset").asInt());
      assertEquals(Set.of(expected.get(offset)), resourceIds(page));
      walked.addAll(resourceIds(page));
      String next = page.path("paging").path("next").asText("");
      if (offset < 2) {
        assertFalse(next.isBlank(), page.toString());
        URI uri = URI.create(next);
        path = uri.getRawPath() + "?" + uri.getRawQuery();
      }
    }
    assertEquals(expected, walked);
    String base = route + "?category_id=" + enc(categoryId) + "&sharing=shared-with-" + sharing + query;
    JsonNode reverse = get(base + "&sort=-name&limit=2&offset=1", user2Auth);
    assertEquals(3, reverse.path("totalCount").asInt());
    assertEquals(List.of(expected.get(1), expected.get(0)),
        java.util.stream.StreamSupport.stream(reverse.path("resources").spliterator(), false)
            .map(row -> row.path("@id").asText()).toList());
    JsonNode beyond = get(base + "&limit=1&offset=3", user2Auth);
    assertEquals(3, beyond.path("totalCount").asInt());
    assertEquals(Set.of(), resourceIds(beyond));
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "{0}, shared-with-{1}, query={2}")
  @org.junit.jupiter.params.provider.MethodSource("categorySharingQueries")
  void aMissingCategoryNeverReturnsUnrelatedSharedArtifacts(String route, String sharing, String query) throws Exception {
    String base = route + "?category_id=" + enc(categoryId + "-missing") + query;
    for (String path : List.of(base, base + "&sharing=shared-with-" + sharing)) {
      JsonNode page = get(path, user2Auth);
      assertEquals(0, page.path("totalCount").asInt(), page.toString());
      assertEquals(Set.of(), resourceIds(page));
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"me, ''", "me, &q=*", "everybody, ''", "everybody, &q=*"})
  void categorySharingContinuationKeepsItsFilters(String sharing, String query) throws Exception {
    String base = "/search-deep?category_id=" + enc(categoryId) + "&sharing=shared-with-" + sharing
        + "&sort=name&limit=1" + query;
    List<String> walked = new ArrayList<>();
    String path = base + "&continuation=start";
    for (int i = 0; i < 3; i++) {
      JsonNode page = get(path, user2Auth);
      assertEquals(3, page.path("totalCount").asInt());
      assertEquals(Set.of(templateIri(templateId("category-" + sharing + "-" + i))), resourceIds(page));
      walked.addAll(resourceIds(page));
      if (i == 0) {
        String token = page.path("continuation").asText();
        assertFalse(token.isBlank(), page.toString());
        get(base.replace(enc(categoryId), enc(otherCategoryId)) + "&continuation=" + enc(token), user2Auth, 400);
        get(base.replace("shared-with-" + sharing, "shared-with-" + (sharing.equals("me") ? "everybody" : "me"))
            + "&continuation=" + enc(token), user2Auth, 400);
      }
      if (i < 2) {
        URI next = URI.create(page.path("paging").path("next").asText());
        path = next.getRawPath() + "?" + next.getRawQuery();
      }
    }
    assertEquals(3, new HashSet<>(walked).size());
  }

  @AfterAll
  static void oneTimeTearDown() throws Exception {
    try {
      if (openSearch != null) {
        try {
          if (createdIndex) {
            openSearch.indices().delete(new DeleteIndexRequest(INDEX_NAME), RequestOptions.DEFAULT);
          }
        } finally {
          openSearch.close();
        }
      }
    } finally {
      SERVER.after();
    }
  }

  @Test
  void termSearchReturnsOnlyDocumentsTheCallerMayRead() throws Exception {
    Set<String> ownerResults = resourceIds(get("/search?q=" + enc(TERM) + "&limit=20", user1Auth));
    assertEquals(Set.of(templateIri(PRIVATE_ID), templateIri(SHARED_ID)), ownerResults);

    Set<String> readerResults = resourceIds(get("/search?q=" + enc(TERM) + "&limit=20", user2Auth));
    assertEquals(Set.of(templateIri(SHARED_ID)), readerResults);
    assertFalse(readerResults.contains(templateIri(PRIVATE_ID)));
  }

  static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> sharingViews() {
    return java.util.stream.Stream.of("", "shared-with-me", "shared-with-everybody").flatMap(sharing ->
        java.util.stream.Stream.of(false, true).flatMap(owner ->
            java.util.stream.Stream.of("/search?", "/search-deep?", "/search-deep?continuation=start&")
                .map(route -> org.junit.jupiter.params.provider.Arguments.of(sharing, owner, route))));
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "sharing={0}, owner={1}, route={2}")
  @org.junit.jupiter.params.provider.MethodSource("sharingViews")
  void sharingViewReachesEveryIndexedRoute(String sharing, boolean owner, String route) throws Exception {
    Set<String> expected = sharing.equals("shared-with-everybody") || sharing.equals("shared-with-me") && owner
        ? Set.of() : owner ? Set.of(templateIri(PRIVATE_ID), templateIri(SHARED_ID)) : Set.of(templateIri(SHARED_ID));
    JsonNode result = get(route + "q=" + enc(TERM) + "&sharing=" + enc(sharing) + "&limit=20", owner ? user1Auth : user2Auth);
    assertEquals(expected, resourceIds(result));
    assertEquals(expected.size(), result.path("totalCount").asInt());
  }

  @Test
  void continuationRejectsChangingItsSharingView() throws Exception {
    JsonNode first = get("/search-deep?q=" + enc(WALK_TERM) + "&limit=1&continuation=start", user2Auth);
    String continuation = first.path("continuation").asText();
    org.junit.jupiter.api.Assertions.assertFalse(continuation.isBlank());
    get("/search-deep?q=" + enc(WALK_TERM) + "&limit=1&continuation=" + enc(continuation)
        + "&sharing=shared-with-me", user2Auth, 400);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"/search?", "/search-deep?", "/search-deep?continuation=start&"})
  void unknownSharingViewIsRejected(String route) throws Exception {
    get(route + "q=" + enc(TERM) + "&sharing=typo", user2Auth, 400);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"/search?", "/search-deep?", "/search-deep?continuation=start&"})
  void malformedExpressionsAreClientErrors(String route) throws Exception {
    for (String query : List.of("\"Rad", "Rad AND (")) {
      get(route + "q=" + enc(query), user2Auth, 400);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"/search?", "/search-deep?", "/search-deep?continuation=start&"})
  void returnedPaginationLinksPreserveTheExpression(String route) throws Exception {
    String query = "\"" + WALK_TERM + "\" AND NOT nonexistent";
    String path = route + "q=" + enc(query) + "&limit=2";
    Set<String> walked = new HashSet<>();
    int pages = 0;
    while (path != null && pages++ < 5) {
      JsonNode page = get(path, user2Auth);
      assertEquals(5, page.path("totalCount").asInt());
      for (String id : resourceIds(page)) {
        org.junit.jupiter.api.Assertions.assertTrue(walked.add(id), "page must not repeat a result");
      }
      String next = page.path("paging").path("next").asText("");
      if (next.isBlank()) {
        path = null;
      } else {
        URI uri = URI.create(next);
        String encodedQuery = java.util.Arrays.stream(uri.getRawQuery().split("&"))
            .filter(part -> part.startsWith("q=")).findFirst().orElseThrow().substring(2);
        assertEquals(query, java.net.URLDecoder.decode(encodedQuery, StandardCharsets.UTF_8));
        path = uri.getRawPath() + "?" + uri.getRawQuery();
      }
    }
    assertEquals(3, pages);
    assertEquals(5, walked.size());
  }

  @Test
  void trustedProxyHttpsIsRetainedInPaginationLinks() throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort()
        + "/search?q=" + enc(WALK_TERM) + "&limit=1"))
        .header("Authorization", user2Auth)
        .header("X-Forwarded-Proto", "https")
        .header("X-Forwarded-Host", "resource.example.org")
        .header("X-Forwarded-Port", "443").GET().build();
    var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode());
    var paging = JsonMapper.STRICT_MAPPER.readTree(response.body()).path("paging");
    assertFalse(paging.path("next").asText().isBlank());
    for (JsonNode link : paging) {
      if (!link.isTextual() || link.asText().isBlank()) continue;
      URI uri = URI.create(link.asText());
      assertEquals("https", uri.getScheme());
      assertEquals("resource.example.org", uri.getHost());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"/search?", "/search-deep?", "/search-deep?continuation=start&"})
  void literalPercentAndBracesSurviveRealHttpPagination(String route) throws Exception {
    for (String query : List.of("\"C%2B%2B\"", "\"Rad%22\"", "\"Rad%2522\"", "\"{Rad}\"", "\"Rad dose\"")) {
      JsonNode page = get(route + "q=" + enc(query) + "&limit=1", user2Auth);
      for (JsonNode value : page.path("paging")) {
        URI uri = URI.create(value.asText());
        Map<String, String> params = java.util.Arrays.stream(uri.getRawQuery().split("&"))
            .map(p -> p.split("=", 2)).collect(java.util.stream.Collectors.toMap(p -> p[0],
                p -> java.net.URLDecoder.decode(p[1], StandardCharsets.UTF_8)));
        assertEquals(query, params.get("q"));
        if (params.containsKey("offset")) org.junit.jupiter.api.Assertions.assertTrue(Integer.parseInt(params.get("offset")) >= 0);
        get(uri.getRawPath() + "?" + uri.getRawQuery(), user2Auth);
      }
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"/search?", "/search-deep?", "/search-deep?continuation=start&"})
  void templateSelectorCannotBeSilentlyDroppedByTextQuery(String route) throws Exception {
    for (String query : List.of(TERM, "*")) {
      get(route + "q=" + enc(query) + "&is_based_on="
          + enc("https://repo.metadatacenter.org/templates/00000000-0000-0000-0000-000000000000"), user2Auth, 400);
    }
  }

  @Test
  void searchDeepContinuationReturnsEveryPermittedDocumentExactlyOnce() throws Exception {
    List<String> walked = new ArrayList<>();
    String continuation = "start";
    int requests = 0;

    while (continuation != null && requests++ < 10) {
      JsonNode page = get("/search-deep?q=" + enc(WALK_TERM)
          + "&limit=2&continuation=" + enc(continuation), user2Auth);
      for (JsonNode resource : page.path("resources")) {
        walked.add(resource.path("@id").asText());
      }
      continuation = page.path("continuation").isTextual()
          ? page.path("continuation").asText()
          : null;
    }

    assertEquals(5, walked.size());
    assertEquals(5, new HashSet<>(walked).size());
    assertEquals(SEEDED_DOCUMENT_IDS.stream()
            .filter(id -> id.contains("walk-"))
            .map(IndexedSearchOpenSearchIT::templateIri)
            .collect(java.util.stream.Collectors.toSet()),
        new HashSet<>(walked));
  }

  @Test
  void continuationMustNotReturnMetadataAfterTheIndexedGrantIsRevoked() throws Exception {
    String term = "revocationprobe" + RUN.replace("-", "");
    String reader = TestAuthUtil.getTestUser2(cedarConfig).getId();
    for (int i = 0; i < 3; i++) {
      String id = templateId("revocation-" + i);
      index(id, term + " confidential " + i, List.of(readKey(reader)));
    }
    refresh();
    JsonNode first = get("/search-deep?q=" + enc(term) + "&limit=1&continuation=start", user2Auth);
    assertEquals(1, resourceIds(first).size(), first.toString());
    String continuation = first.path("continuation").asText();
    org.junit.jupiter.api.Assertions.assertTrue(!continuation.isBlank(), first.toString());

    // The live index has caught up completely with revocation before either next request.
    for (int i = 0; i < 3; i++) {
      setReaderGrant(templateId("revocation-" + i), false);
      index(templateId("revocation-" + i), term + " confidential " + i, List.of());
    }
    refresh();
    assertEquals(Set.of(), resourceIds(get("/search?q=" + enc(term) + "&limit=20", user2Auth)),
        "fresh search must prove that the indexed grant has gone");
    assertEquals(Set.of(), resourceIds(get("/search-deep?q=" + enc(term)
        + "&limit=1&continuation=start", user2Auth)), "a fresh snapshot must also deny access");

    JsonNode continued = get("/search-deep?q=" + enc(term) + "&limit=1&continuation="
        + enc(continuation), user2Auth);
    assertEquals(Set.of(), resourceIds(continued),
        "an old continuation must not expose revoked metadata after graph and live index deny it: "
            + continued.path("resources"));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"/search?", "/search-deep?", "/search-deep?continuation=start&"})
  void movedSubtreeUsesCurrentOpennessAndGrantsAfterAnOldIndexWrite(String route) throws Exception {
    String term = "moveprobe" + UUID.randomUUID().toString().replace("-", "");
    String revoked = templateId(term + "-revoked");
    String retained = templateId(term + "-retained");
    String reader = TestAuthUtil.getTestUser2(cedarConfig).getId();
    index(revoked, term + " revoked", List.of(readKey(reader)));
    index(retained, term + " retained", List.of(readKey(reader)));
    var folders = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig)));
    var home = folders.findHomeFolderOf().getResourceId();
    var openParent = new org.metadatacenter.model.folderserver.basic.FolderServerFolder();
    openParent.setName(term + " public");
    var openId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(org.metadatacenter.id.CedarFolderId.class);
    org.junit.jupiter.api.Assertions.assertNotNull(folders.createFolderAsChildOfId(openParent, home, openId));
    var child = new org.metadatacenter.model.folderserver.basic.FolderServerFolder();
    child.setName(term + " subtree");
    var childId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(org.metadatacenter.id.CedarFolderId.class);
    org.junit.jupiter.api.Assertions.assertNotNull(folders.createFolderAsChildOfId(child, openId, childId));
    org.junit.jupiter.api.Assertions.assertTrue(folders.setOpen(openId));
    for (String id : List.of(revoked, retained)) {
      org.junit.jupiter.api.Assertions.assertTrue(folders.moveResource(CedarTemplateId.build(templateIri(id)), childId));
    }
    refresh();
    JsonNode before = get(route + "q=" + enc(term) + "&limit=20", user2Auth);
    assertEquals(2, resourceIds(before).size());
    before.path("resources").forEach(hit -> org.junit.jupiter.api.Assertions.assertTrue(hit.path("isOpenImplicitly").asBoolean()));

    // The old index payload is already prepared. Publish it after the real graph move and revocation.
    var stale = openSearch.get(new org.opensearch.action.get.GetRequest(INDEX_NAME, revoked), RequestOptions.DEFAULT).getSourceAsMap();
    org.junit.jupiter.api.Assertions.assertTrue(folders.moveFolder(childId, home));
    setReaderGrant(revoked, false);
    openSearch.index(new IndexRequest(INDEX_NAME).id(revoked).source(stale), RequestOptions.DEFAULT);
    refresh();
    JsonNode after = get(route + "q=" + enc(term) + "&limit=20", user2Auth);
    assertEquals(Set.of(templateIri(retained)), resourceIds(after), "the stale index must not restore revoked access");
    assertFalse(after.path("resources").get(0).path("isOpenImplicitly").asBoolean(),
        "moving out of the open ancestor removes inherited openness without removing a direct read grant");
  }

  private static void setReaderGrant(String documentId, boolean grant) throws Exception {
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var reader = TestAuthUtil.getTestUser2(cedarConfig);
    var id = CedarTemplateId.build(templateIri(documentId));
    var request = new ResourcePermissionsRequest();
    request.setOwner(new ResourcePermissionUser(owner.getId()));
    if (grant) request.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(reader.getId()), ResourceRole.VIEWER));
    var result = CedarDataServices.getInstance()
        .getResourcePermissionServiceSession(CedarRequestContextFactory.fromUser(owner))
        .updateResourcePermissions(id, request);
    assertFalse(result.isError(), "graph permission change must succeed");
    assertEquals(grant, CedarDataServices.getInstance()
        .getResourcePermissionServiceSession(CedarRequestContextFactory.fromUser(reader))
        .userHasRole(id, ResourceRole.VIEWER), "prove the live graph grant changed");
  }

  private static JsonNode get(String path, String authHeader) throws Exception {
    return get(path, authHeader, 200);
  }

  private static JsonNode get(String path, String authHeader, int status) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Authorization", authHeader)
        .GET()
        .build();
    HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(status, response.statusCode(), response.body());
    return JsonMapper.STRICT_MAPPER.readTree(response.body());
  }

  private static Set<String> resourceIds(JsonNode response) {
    Set<String> ids = new HashSet<>();
    for (JsonNode resource : response.path("resources")) {
      ids.add(resource.path("@id").asText());
    }
    return ids;
  }

  private static void index(String documentId, String name, List<String> users) throws Exception {
    String cedarId = templateIri(documentId);
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var ownerContext = CedarRequestContextFactory.fromUser(owner);
    if (!SEEDED_DOCUMENT_IDS.contains(documentId)) {
      var folders = CedarDataServices.getInstance().getFolderServiceSession(ownerContext);
      FolderServerTemplate template = new FolderServerTemplate();
      template.setId(cedarId);
      template.setName(name);
      template.setVersion("0.0.1");
      template.setPublicationStatus("bibo:draft");
      org.junit.jupiter.api.Assertions.assertNotNull(
          folders.createResourceAsChildOfId(template, folders.findHomeFolderOf().getResourceId()));
    }
    setReaderGrant(documentId, users.contains(readKey(TestAuthUtil.getTestUser2(cedarConfig).getId())));
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("@id", cedarId);
    info.put("resourceType", "template");
    info.put("schema:name", name);
    info.put("ownedBy", owner.getId());

    Map<String, Object> document = new LinkedHashMap<>();
    document.put("cid", cedarId);
    document.put("summaryText", name);
    document.put("users", users);
    document.put("info", info);

    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
    SEEDED_DOCUMENT_IDS.add(documentId);
  }

  private static void refresh() throws Exception {
    openSearch.indices().refresh(new RefreshRequest(INDEX_NAME), RequestOptions.DEFAULT);
  }

  private static String templateId(String suffix) {
    return "search-wire-it-" + RUN + "-" + suffix;
  }

  private static String templateIri(String documentId) {
    return "https://repo.metadatacenter.org/templates/" + documentId;
  }

  private static String readKey(String userId) {
    return CedarNodeMaterializedPermissions.getKey(userId, ResourceRole.VIEWER);
  }

  private static String enc(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String testMapping() {
    return """
        {"properties":{
          "cid":{"type":"keyword"},
          "summaryText":{"type":"text","fields":{"raw":{"type":"text","analyzer":"standard"}}},
          "users":{"type":"keyword"},
          "categories":{"type":"keyword"},
          "computedEverybodyPermission":{"type":"keyword"},
          "info":{"properties":{
            "@id":{"type":"keyword"},
            "resourceType":{"type":"keyword"},
            "ownedBy":{"type":"keyword"},
            "schema:name":{"type":"keyword","fields":{"raw":{"type":"text","analyzer":"standard"}}}
          }}
        }}
        """;
  }
}
