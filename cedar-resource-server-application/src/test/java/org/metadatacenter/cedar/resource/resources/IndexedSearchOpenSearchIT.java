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
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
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
  private static final String VC_TERM = "vcpermissionprobe" + RUN.replace("-", "");
  private static final String VC_SHARING_TERM = "vcsharingprobe" + RUN.replace("-", "");
  private static final String VC_WALK_TERM = "vcwalkprobe" + RUN.replace("-", "");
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
  private static String vcPrivateIri;
  private static String vcSharedIri;
  private static String vcMixedTemplateIri;
  private static String vcSharingPrivateIri;
  private static String vcSharingSharedIri;
  private static String vcSharingEverybodyIri;
  private static final List<String> vcWalkIris = new ArrayList<>();
  private static String vcCategoryId;
  private static String vcOtherCategoryId;
  private static final Map<String, List<String>> vcCategorizedBySharing = new LinkedHashMap<>();
  private static final Map<String, String> vcCategoryTemplateBySharing = new LinkedHashMap<>();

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
    try (var input = IndexedSearchOpenSearchIT.class.getResourceAsStream("/cedar-search.json")) {
      org.junit.jupiter.api.Assertions.assertNotNull(input, "/cedar-search.json must be on the classpath");
      JsonNode definition = JsonMapper.STRICT_MAPPER.readTree(input);
      openSearch.indices().create(new CreateIndexRequest(INDEX_NAME)
          .settings(definition.get("settings").toString(), XContentType.JSON)
          .mapping(definition.at("/mappings/_doc").toString(), XContentType.JSON), RequestOptions.DEFAULT);
    }
    createdIndex = true;

    index(PRIVATE_ID, TERM + " private", List.of(readKey(user1Id)));
    index(SHARED_ID, TERM + " shared", List.of(readKey(user1Id), readKey(user2Id)));
    for (int i = 0; i < 5; i++) {
      index(templateId("walk-" + i), WALK_TERM + " " + i, List.of(readKey(user2Id)));
    }
    seedCategorySharingIntersection();
    seedValueConstraintFixtures();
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
      @SuppressWarnings("unchecked")
      Map<String, Object> docInfo = new LinkedHashMap<>((Map<String, Object>) document.get("info"));
      docInfo.put("everybodyPermission", "read");
      document.put("info", docInfo);
    }
    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
  }

  private static void seedValueConstraintFixtures() throws Exception {
    String user1Id = TestAuthUtil.getTestUser1(cedarConfig).getId();
    String user2Id = TestAuthUtil.getTestUser2(cedarConfig).getId();

    vcPrivateIri = newValueConstraintIri();
    vcSharedIri = newValueConstraintIri();
    indexValueConstraint(vcPrivateIri, VC_TERM + " private", List.of(readKey(user1Id)));
    indexValueConstraint(vcSharedIri, VC_TERM + " shared", List.of(readKey(user1Id), readKey(user2Id)));
    String mixedTemplateDocId = templateId("vc-mixed-template");
    index(mixedTemplateDocId, VC_TERM + " template", List.of(readKey(user1Id), readKey(user2Id)));
    vcMixedTemplateIri = templateIri(mixedTemplateDocId);

    vcSharingPrivateIri = newValueConstraintIri();
    vcSharingSharedIri = newValueConstraintIri();
    vcSharingEverybodyIri = newValueConstraintIri();
    indexValueConstraint(vcSharingPrivateIri, VC_SHARING_TERM + " private", List.of(readKey(user1Id)));
    indexValueConstraint(vcSharingSharedIri, VC_SHARING_TERM + " shared", List.of(readKey(user1Id), readKey(user2Id)));
    indexValueConstraint(vcSharingEverybodyIri, VC_SHARING_TERM + " everybody", List.of(readKey(user1Id)));
    grantEverybodyAndIndex(CedarValueConstraintId.build(vcSharingEverybodyIri),
        valueConstraintDocumentId(vcSharingEverybodyIri));

    for (int i = 0; i < 5; i++) {
      String walkIri = newValueConstraintIri();
      indexValueConstraint(walkIri, VC_WALK_TERM + " " + i, List.of(readKey(user2Id)));
      vcWalkIris.add(walkIri);
    }

    seedValueConstraintCategorySharingIntersection();
  }

  private static void seedValueConstraintCategorySharingIntersection() throws Exception {
    var context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(context);
    var root = categories.getRootCategory().getResourceId();
    vcCategoryId = categories.createCategory(root, "VC Intersection " + RUN, "VC search filter fixture", null).getId();
    vcOtherCategoryId = categories.createCategory(root, "VC Outside " + RUN, "VC search filter fixture", null).getId();
    for (String sharing : List.of("me", "everybody")) {
      List<String> matches = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        matches.add(indexCategorizedValueConstraint("VC Match " + i, vcCategoryId, sharing));
      }
      vcCategorizedBySharing.put(sharing, List.copyOf(matches));
      // Sorts before every VC match: proves category and type filters run before sorting and paging.
      indexCategorizedValueConstraint("AAA outside vc", vcOtherCategoryId, sharing);
      vcCategoryTemplateBySharing.put(sharing,
          indexCategorizedTemplateForVcSuite("vc-cat-template-" + sharing, "AAA template in vc category", vcCategoryId, sharing));
    }
    indexCategorizedValueConstraint("AAA private vc", vcCategoryId, "private");
  }

  private static String indexCategorizedValueConstraint(String name, String category, String sharing) throws Exception {
    String cedarId = newValueConstraintIri();
    String documentId = valueConstraintDocumentId(cedarId);
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var reader = TestAuthUtil.getTestUser2(cedarConfig);
    List<String> users = sharing.equals("me") ? List.of(readKey(owner.getId()), readKey(reader.getId()))
        : List.of(readKey(owner.getId()));
    indexValueConstraint(cedarId, name, users);
    var context = CedarRequestContextFactory.fromUser(owner);
    var id = CedarValueConstraintId.build(cedarId);
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(context);
    org.junit.jupiter.api.Assertions.assertTrue(categories.attachCategoryToArtifact(
        org.metadatacenter.id.CedarCategoryId.build(category), id));
    var document = openSearch.get(new org.opensearch.action.get.GetRequest(INDEX_NAME, documentId),
        RequestOptions.DEFAULT).getSourceAsMap();
    document.put("categories", List.of(category));
    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
    if (sharing.equals("everybody")) {
      grantEverybodyAndIndex(id, documentId);
    }
    return cedarId;
  }

  private static String indexCategorizedTemplateForVcSuite(String suffix, String name, String category, String sharing)
      throws Exception {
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
    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
    if (sharing.equals("everybody")) {
      grantEverybodyAndIndex(id, documentId);
    }
    return templateIri(documentId);
  }

  private static void grantEverybodyAndIndex(CedarArtifactId id, String documentId) throws Exception {
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var context = CedarRequestContextFactory.fromUser(owner);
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
    var document = openSearch.get(new org.opensearch.action.get.GetRequest(INDEX_NAME, documentId),
        RequestOptions.DEFAULT).getSourceAsMap();
    document.put("computedEverybodyPermission", "read");
    @SuppressWarnings("unchecked")
    Map<String, Object> docInfo = new LinkedHashMap<>((Map<String, Object>) document.get("info"));
    docInfo.put("everybodyPermission", "read");
    document.put("info", docInfo);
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
  void templateSelectorComposesWithTextQueryWithoutReturningNonInstances(String route) throws Exception {
    // Unknown template returns 0 instances rather than 400 or leaking templates matching q.
    for (String query : List.of(TERM, "*")) {
      JsonNode empty = get(route + "q=" + enc(query) + "&is_based_on="
          + enc("https://repo.metadatacenter.org/templates/00000000-0000-0000-0000-000000000000"), user2Auth, 200);
      assertEquals(0, empty.path("totalCount").asInt(), empty.toString());
      assertEquals(Set.of(), resourceIds(empty));
    }
  }

  @Test
  void unifiedOpenSearchViewsSupportSharingOwnedByMeModifiedBoundsAndEnforceShallowWindowCap() throws Exception {
    // Locked Decision #3: shallow /search enforces the standard 10k window cap across all OpenSearch-backed views.
    int maxWindow = cedarConfig.getElasticsearchConfig().getMaxResultWindow();
    for (String view : List.of(
        "/search?offset=" + maxWindow + "&limit=1",
        "/search?q=*&offset=" + maxWindow + "&limit=1",
        "/search?sharing=shared-with-me&offset=" + maxWindow + "&limit=1",
        "/search?sharing=shared-with-everybody&offset=" + maxWindow + "&limit=1",
        "/search?sharing=owned-by-me&offset=" + maxWindow + "&limit=1",
        "/search?is_based_on=" + enc(templateIri(PRIVATE_ID)) + "&offset=" + maxWindow + "&limit=1")) {
      JsonNode refusal = get(view, user1Auth, 400);
      org.junit.jupiter.api.Assertions.assertTrue(refusal.path("message").asText().contains("/search-deep"),
          view + ": " + refusal);
    }

    // sharing=owned-by-me filters strictly to the caller's owned resources across all routes.
    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      JsonNode ownerOwned = get(route + "q=" + enc(TERM) + "&sharing=owned-by-me&limit=20", user1Auth);
      assertEquals(Set.of(templateIri(PRIVATE_ID), templateIri(SHARED_ID)), resourceIds(ownerOwned));
      JsonNode readerOwned = get(route + "q=" + enc(TERM) + "&sharing=owned-by-me&limit=20", user2Auth);
      assertEquals(Set.of(), resourceIds(readerOwned));
    }

    // VIEW_ALL, VIEW_SHARED_WITH_ME, VIEW_SHARED_WITH_EVERYBODY run on OpenSearch with modified_* bounds.
    JsonNode sharedWithMe = get("/search?sharing=shared-with-me&resource_types=template&limit=100", user2Auth);
    org.junit.jupiter.api.Assertions.assertTrue(resourceIds(sharedWithMe).contains(templateIri(SHARED_ID)),
        sharedWithMe.toString());
    JsonNode future = get("/search?sharing=shared-with-me&modified_after=2099-01-01T00:00:00Z", user2Auth);
    assertEquals(0, future.path("totalCount").asInt(), future.toString());

    // VIEW_ALL value-constraint listing on /search-deep?continuation=start now returns a real followable continuation.
    JsonNode firstVc = get("/search-deep?resource_types=value-constraint&version=all&limit=1&continuation=start", user1Auth);
    org.junit.jupiter.api.Assertions.assertTrue(firstVc.path("totalCount").asInt() >= 2, firstVc.toString());
    URI nextVc = URI.create(firstVc.path("paging").path("next").asText());
    assertEquals("/search-deep", nextVc.getPath());
    org.junit.jupiter.api.Assertions.assertTrue(nextVc.getRawQuery().contains("continuation="), nextVc.toString());
    JsonNode secondVc = get(nextVc.getPath() + "?" + nextVc.getRawQuery(), user1Auth);
    assertEquals(1, secondVc.path("currentOffset").asInt());
    assertEquals(1, secondVc.path("resources").size());
    org.junit.jupiter.api.Assertions.assertNotEquals(firstVc.at("/resources/0/@id"), secondVc.at("/resources/0/@id"));
  }

  @Test
  void publicationStatusExcludesInstancesAndFoldersOnRest() throws Exception {
    String tag = "pubstatprobe" + UUID.randomUUID().toString().replace("-", "");
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var folders = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(owner));
    var homeId = folders.findHomeFolderOf().getResourceId();

    var folderId = createSubfolder(folders, homeId, tag + " Folder");
    indexRichFolder(folderId, tag + " Folder", List.of(), List.of(homeId.getId()), false);
    String draftId = indexRichTemplate("ps-draft-" + tag, tag + " Draft", "d", null, "0.1.0", "bibo:draft",
        "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false, List.of());
    String publishedId = indexRichTemplate("ps-pub-" + tag, tag + " Published", "d", null, "1.0.0", "bibo:published",
        "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false, List.of());
    String instId = indexAnswer(publishedId, tag + " Instance", List.of(true), true);
    refresh();

    // Locked Decision #2: publication_status=bibo:draft / bibo:published excludes folders and instances
    // across /search, /search-deep offset, and /search-deep continuation, including latest-by-status and explicit types.
    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      String base = route + "q=" + enc(tag) + "&limit=20";
      assertEquals(Set.of(draftId), resourceIds(get(base + "&publication_status=bibo:draft", user1Auth)), route);
      assertEquals(Set.of(publishedId), resourceIds(get(base + "&publication_status=bibo:published", user1Auth)), route);
      assertEquals(Set.of(folderId.getId(), draftId, publishedId, instId),
          resourceIds(get(base + "&publication_status=all", user1Auth)), route);
      assertEquals(Set.of(publishedId),
          resourceIds(get(base + "&version=latest-by-status&publication_status=bibo:published", user1Auth)), route);
      assertEquals(Set.of(draftId),
          resourceIds(get(base + "&version=latest-by-status&publication_status=bibo:draft", user1Auth)), route);
      assertEquals(Set.of(),
          resourceIds(get(base + "&resource_types=folder&publication_status=bibo:draft", user1Auth)), route);
      assertEquals(Set.of(),
          resourceIds(get(base + "&resource_types=instance&publication_status=bibo:published", user1Auth)), route);
      assertEquals(Set.of(draftId),
          resourceIds(get(base + "&resource_types=folder,template&publication_status=bibo:draft", user1Auth)), route);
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

  // ── First-class value constraints ────────────────────────────────────────────

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"/search?", "/search-deep?", "/search-deep?continuation=start&"})
  void valueConstraintSearchRespectsPermissionsAndTypeFilters(String route) throws Exception {
    // Default search (no resource_types) includes accessible value constraints alongside templates.
    JsonNode ownerDefault = get(route + "q=" + enc(VC_TERM) + "&limit=20", user1Auth);
    assertEquals(Set.of(vcPrivateIri, vcSharedIri, vcMixedTemplateIri), resourceIds(ownerDefault), ownerDefault.toString());
    assertEquals(3, ownerDefault.path("totalCount").asInt(), ownerDefault.toString());

    JsonNode readerDefault = get(route + "q=" + enc(VC_TERM) + "&limit=20", user2Auth);
    assertEquals(Set.of(vcSharedIri, vcMixedTemplateIri), resourceIds(readerDefault), readerDefault.toString());
    assertEquals(2, readerDefault.path("totalCount").asInt(), readerDefault.toString());
    assertFalse(resourceIds(readerDefault).contains(vcPrivateIri));

    // Explicit value-constraint type filter returns only permitted value constraints.
    JsonNode ownerVcOnly = get(route + "q=" + enc(VC_TERM) + "&resource_types=value-constraint&limit=20", user1Auth);
    assertEquals(Set.of(vcPrivateIri, vcSharedIri), resourceIds(ownerVcOnly), ownerVcOnly.toString());
    assertEquals(2, ownerVcOnly.path("totalCount").asInt(), ownerVcOnly.toString());
    ownerVcOnly.path("resources").forEach(row ->
        assertEquals(CedarResourceType.VALUE_CONSTRAINT.getValue(), row.path("resourceType").asText(), row.toString()));

    JsonNode readerVcOnly = get(route + "q=" + enc(VC_TERM) + "&resource_types=value-constraint&limit=20", user2Auth);
    assertEquals(Set.of(vcSharedIri), resourceIds(readerVcOnly), readerVcOnly.toString());
    assertEquals(1, readerVcOnly.path("totalCount").asInt(), readerVcOnly.toString());
    assertEquals(CedarResourceType.VALUE_CONSTRAINT.getValue(),
        readerVcOnly.path("resources").get(0).path("resourceType").asText());

    // Narrow filter excluding value-constraint returns only the sibling template.
    JsonNode templateOnly = get(route + "q=" + enc(VC_TERM) + "&resource_types=template&limit=20", user1Auth);
    assertEquals(Set.of(vcMixedTemplateIri), resourceIds(templateOnly), templateOnly.toString());
    assertEquals(1, templateOnly.path("totalCount").asInt(), templateOnly.toString());

    // Mixed explicit filter returns both value constraints and templates within caller permissions.
    JsonNode readerMixed = get(route + "q=" + enc(VC_TERM) + "&resource_types=value-constraint,template&limit=20", user2Auth);
    assertEquals(Set.of(vcSharedIri, vcMixedTemplateIri), resourceIds(readerMixed), readerMixed.toString());
    assertEquals(2, readerMixed.path("totalCount").asInt(), readerMixed.toString());
  }

  static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> vcSharingViews() {
    List<org.junit.jupiter.params.provider.Arguments> cases = new ArrayList<>();
    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      cases.add(org.junit.jupiter.params.provider.Arguments.of("", true, route));
      cases.add(org.junit.jupiter.params.provider.Arguments.of("", false, route));
      cases.add(org.junit.jupiter.params.provider.Arguments.of("shared-with-me", true, route));
      cases.add(org.junit.jupiter.params.provider.Arguments.of("shared-with-me", false, route));
      cases.add(org.junit.jupiter.params.provider.Arguments.of("shared-with-everybody", false, route));
    }
    return cases.stream();
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "sharing={0}, owner={1}, route={2}")
  @org.junit.jupiter.params.provider.MethodSource("vcSharingViews")
  void valueConstraintSharingViewReachesEveryIndexedRoute(String sharing, boolean owner, String route) throws Exception {
    Set<String> expected;
    if (sharing.equals("shared-with-me")) {
      expected = owner ? Set.of() : Set.of(vcSharingSharedIri);
    } else if (sharing.equals("shared-with-everybody")) {
      expected = Set.of(vcSharingEverybodyIri);
    } else {
      expected = owner
          ? Set.of(vcSharingPrivateIri, vcSharingSharedIri, vcSharingEverybodyIri)
          : Set.of(vcSharingSharedIri, vcSharingEverybodyIri);
    }
    String auth = owner ? user1Auth : user2Auth;
    for (String typeFilter : List.of("", "&resource_types=value-constraint")) {
      JsonNode result = get(route + "q=" + enc(VC_SHARING_TERM) + "&sharing=" + enc(sharing) + typeFilter + "&limit=20",
          auth);
      assertEquals(expected, resourceIds(result), result.toString());
      assertEquals(expected.size(), result.path("totalCount").asInt(), result.toString());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "{0}, shared-with-{1}, query={2}")
  @org.junit.jupiter.params.provider.MethodSource("categorySharingQueries")
  void valueConstraintCategoryAndSharingIntersectBeforeSortingCountingAndPaging(String route, String sharing, String query)
      throws Exception {
    String path = route + "?category_id=" + enc(vcCategoryId) + "&sharing=shared-with-" + sharing
        + "&resource_types=value-constraint&limit=1&sort=name" + query;
    List<String> expected = vcCategorizedBySharing.get(sharing);
    List<String> walked = new ArrayList<>();
    for (int offset = 0; offset < 3; offset++) {
      JsonNode page = get(path, user2Auth);
      assertEquals(3, page.path("totalCount").asInt(), page.toString());
      assertEquals(offset, page.path("currentOffset").asInt());
      assertEquals(Set.of(expected.get(offset)), resourceIds(page), page.toString());
      walked.addAll(resourceIds(page));
      String next = page.path("paging").path("next").asText("");
      if (offset < 2) {
        assertFalse(next.isBlank(), page.toString());
        URI uri = URI.create(next);
        path = uri.getRawPath() + "?" + uri.getRawQuery();
      }
    }
    assertEquals(expected, walked);

    String base = route + "?category_id=" + enc(vcCategoryId) + "&sharing=shared-with-" + sharing
        + "&resource_types=value-constraint" + query;
    JsonNode reverse = get(base + "&sort=-name&limit=2&offset=1", user2Auth);
    assertEquals(3, reverse.path("totalCount").asInt(), reverse.toString());
    assertEquals(List.of(expected.get(1), expected.get(0)),
        java.util.stream.StreamSupport.stream(reverse.path("resources").spliterator(), false)
            .map(row -> row.path("@id").asText()).toList());
    JsonNode beyond = get(base + "&limit=1&offset=3", user2Auth);
    assertEquals(3, beyond.path("totalCount").asInt(), beyond.toString());
    assertEquals(Set.of(), resourceIds(beyond));

    // Without resource_types, both the categorized template and the 3 value constraints appear.
    JsonNode mixed = get(route + "?category_id=" + enc(vcCategoryId) + "&sharing=shared-with-" + sharing
        + "&sort=name&limit=10" + query, user2Auth);
    List<String> expectedMixed = new ArrayList<>();
    expectedMixed.add(vcCategoryTemplateBySharing.get(sharing));
    expectedMixed.addAll(expected);
    assertEquals(4, mixed.path("totalCount").asInt(), mixed.toString());
    assertEquals(expectedMixed,
        java.util.stream.StreamSupport.stream(mixed.path("resources").spliterator(), false)
            .map(row -> row.path("@id").asText()).toList());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"me, ''", "me, &q=*", "everybody, ''", "everybody, &q=*"})
  void valueConstraintCategorySharingContinuationKeepsItsFilters(String sharing, String query) throws Exception {
    String base = "/search-deep?category_id=" + enc(vcCategoryId) + "&sharing=shared-with-" + sharing
        + "&resource_types=value-constraint&sort=name&limit=1" + query;
    List<String> expected = vcCategorizedBySharing.get(sharing);
    List<String> walked = new ArrayList<>();
    String path = base + "&continuation=start";
    for (int i = 0; i < 3; i++) {
      JsonNode page = get(path, user2Auth);
      assertEquals(3, page.path("totalCount").asInt(), page.toString());
      assertEquals(Set.of(expected.get(i)), resourceIds(page), page.toString());
      walked.addAll(resourceIds(page));
      if (i == 0) {
        String token = page.path("continuation").asText();
        assertFalse(token.isBlank(), page.toString());
        get(base.replace("resource_types=value-constraint", "resource_types=template")
            + "&continuation=" + enc(token), user2Auth, 400);
        get(base.replace(enc(vcCategoryId), enc(vcOtherCategoryId))
            + "&continuation=" + enc(token), user2Auth, 400);
        get(base.replace("shared-with-" + sharing, "shared-with-" + (sharing.equals("me") ? "everybody" : "me"))
            + "&continuation=" + enc(token), user2Auth, 400);
      }
      if (i < 2) {
        URI next = URI.create(page.path("paging").path("next").asText());
        path = next.getRawPath() + "?" + next.getRawQuery();
      }
    }
    assertEquals(expected, walked);
  }

  @Test
  void valueConstraintSearchDeepContinuationReturnsEveryPermittedDocumentExactlyOnce() throws Exception {
    List<String> walked = new ArrayList<>();
    String continuation = "start";
    int requests = 0;

    while (continuation != null && requests++ < 10) {
      JsonNode page = get("/search-deep?q=" + enc(VC_WALK_TERM)
          + "&resource_types=value-constraint&limit=2&continuation=" + enc(continuation), user2Auth);
      for (JsonNode resource : page.path("resources")) {
        assertEquals(CedarResourceType.VALUE_CONSTRAINT.getValue(), resource.path("resourceType").asText());
        walked.add(resource.path("@id").asText());
      }
      continuation = page.path("continuation").isTextual()
          ? page.path("continuation").asText()
          : null;
    }

    assertEquals(5, walked.size());
    assertEquals(5, new HashSet<>(walked).size());
    assertEquals(new HashSet<>(vcWalkIris), new HashSet<>(walked));
  }

  @Test
  void valueConstraintContinuationMustNotReturnMetadataAfterTheIndexedGrantIsRevoked() throws Exception {
    String term = "vcrevocationprobe" + UUID.randomUUID().toString().replace("-", "");
    String reader = TestAuthUtil.getTestUser2(cedarConfig).getId();
    List<String> iris = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      String iri = newValueConstraintIri();
      indexValueConstraint(iri, term + " confidential " + i, List.of(readKey(reader)));
      iris.add(iri);
    }
    refresh();
    JsonNode first = get("/search-deep?q=" + enc(term)
        + "&resource_types=value-constraint&limit=1&continuation=start", user2Auth);
    assertEquals(1, resourceIds(first).size(), first.toString());
    String continuation = first.path("continuation").asText();
    org.junit.jupiter.api.Assertions.assertTrue(!continuation.isBlank(), first.toString());

    for (int i = 0; i < 3; i++) {
      String iri = iris.get(i);
      setReaderGrantForArtifact(CedarValueConstraintId.build(iri), false);
      indexValueConstraint(iri, term + " confidential " + i, List.of());
    }
    refresh();
    assertEquals(Set.of(), resourceIds(get("/search?q=" + enc(term) + "&resource_types=value-constraint&limit=20", user2Auth)),
        "fresh search must prove that the indexed grant has gone");
    assertEquals(Set.of(), resourceIds(get("/search-deep?q=" + enc(term)
        + "&resource_types=value-constraint&limit=1&continuation=start", user2Auth)),
        "a fresh snapshot must also deny access");

    JsonNode continued = get("/search-deep?q=" + enc(term)
        + "&resource_types=value-constraint&limit=1&continuation=" + enc(continuation), user2Auth);
    assertEquals(Set.of(), resourceIds(continued),
        "an old continuation must not expose revoked value-constraint metadata after graph and live index deny it: "
            + continued.path("resources"));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"/search?", "/search-deep?", "/search-deep?continuation=start&"})
  void movedValueConstraintSubtreeUsesCurrentOpennessAndGrantsAfterAnOldIndexWrite(String route) throws Exception {
    String term = "vcmoveprobe" + UUID.randomUUID().toString().replace("-", "");
    String revokedIri = newValueConstraintIri();
    String retainedIri = newValueConstraintIri();
    String revokedDocId = valueConstraintDocumentId(revokedIri);
    String reader = TestAuthUtil.getTestUser2(cedarConfig).getId();
    indexValueConstraint(revokedIri, term + " revoked", List.of(readKey(reader)));
    indexValueConstraint(retainedIri, term + " retained", List.of(readKey(reader)));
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
    for (String iri : List.of(revokedIri, retainedIri)) {
      org.junit.jupiter.api.Assertions.assertTrue(folders.moveResource(CedarValueConstraintId.build(iri), childId));
    }
    refresh();
    JsonNode before = get(route + "q=" + enc(term) + "&resource_types=value-constraint&limit=20", user2Auth);
    assertEquals(Set.of(revokedIri, retainedIri), resourceIds(before), before.toString());
    before.path("resources").forEach(hit -> org.junit.jupiter.api.Assertions.assertTrue(hit.path("isOpenImplicitly").asBoolean()));

    var stale = openSearch.get(new org.opensearch.action.get.GetRequest(INDEX_NAME, revokedDocId), RequestOptions.DEFAULT)
        .getSourceAsMap();
    org.junit.jupiter.api.Assertions.assertTrue(folders.moveFolder(childId, home));
    setReaderGrantForArtifact(CedarValueConstraintId.build(revokedIri), false);
    openSearch.index(new IndexRequest(INDEX_NAME).id(revokedDocId).source(stale), RequestOptions.DEFAULT);
    refresh();
    JsonNode after = get(route + "q=" + enc(term) + "&resource_types=value-constraint&limit=20", user2Auth);
    assertEquals(Set.of(retainedIri), resourceIds(after), "the stale index must not restore revoked access");
    assertFalse(after.path("resources").get(0).path("isOpenImplicitly").asBoolean(),
        "moving out of the open ancestor removes inherited openness without removing a direct read grant");
  }

  private static void setReaderGrant(String documentId, boolean grant) throws Exception {
    setReaderGrantForArtifact(CedarTemplateId.build(templateIri(documentId)), grant);
  }

  private static void setReaderGrantForArtifact(CedarArtifactId id, boolean grant) throws Exception {
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var reader = TestAuthUtil.getTestUser2(cedarConfig);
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
    document.put("directUsers", users.stream().filter(k -> !k.startsWith(owner.getId() + "|")).toList());
    document.put("info", info);

    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
    SEEDED_DOCUMENT_IDS.add(documentId);
  }

  private static void indexValueConstraint(String cedarId, String name, List<String> users) throws Exception {
    String documentId = valueConstraintDocumentId(cedarId);
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var ownerContext = CedarRequestContextFactory.fromUser(owner);
    if (!SEEDED_DOCUMENT_IDS.contains(documentId)) {
      var folders = CedarDataServices.getInstance().getFolderServiceSession(ownerContext);
      FolderServerArtifact valueConstraint = ValueConstraintOpenSearchFixtures.newGraphValueConstraint(
          cedarId, name, "0.0.1", BiboStatus.DRAFT);
      org.junit.jupiter.api.Assertions.assertNotNull(
          folders.createResourceAsChildOfId(valueConstraint, folders.findHomeFolderOf().getResourceId()));
    }
    setReaderGrantForArtifact(CedarValueConstraintId.build(cedarId),
        users.contains(readKey(TestAuthUtil.getTestUser2(cedarConfig).getId())));
    Map<String, Object> info = new LinkedHashMap<>();
    info.put("@id", cedarId);
    info.put("resourceType", CedarResourceType.VALUE_CONSTRAINT.getValue());
    info.put("schema:name", name);
    info.put("ownedBy", owner.getId());

    Map<String, Object> document = new LinkedHashMap<>();
    document.put("cid", cedarId);
    document.put("summaryText", name);
    document.put("users", users);
    document.put("directUsers", users.stream().filter(k -> !k.startsWith(owner.getId() + "|")).toList());
    document.put("info", info);

    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
    SEEDED_DOCUMENT_IDS.add(documentId);
  }

  @Test
  void vocabulariesAreListedForEachReaderAndEachFindsItsConstraints() throws Exception {
    String tag = "VS" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    String user1Id = TestAuthUtil.getTestUser1(cedarConfig).getId();
    String user2Id = TestAuthUtil.getTestUser2(cedarConfig).getId();
    String privateIri = newValueConstraintIri();
    String sharedIri = newValueConstraintIri();
    indexValueConstraint(privateIri, tag + " private", List.of(readKey(user1Id)));
    indexValueConstraint(sharedIri, tag + " shared", List.of(readKey(user1Id), readKey(user2Id)));
    citeVocabulary(privateIri, tag + "-Private");
    citeVocabulary(sharedIri, tag + "-Shared");
    refresh();

    String path = "/search/term-sources?q=" + tag.toLowerCase();
    JsonNode owner = get(path, user1Auth);
    assertEquals(2, owner.path("totalCount").asInt(), owner.toString());
    assertEquals("[\"" + tag + "-Private\",\"" + tag + "-Shared\"]", owner.path("termSources").toString());
    JsonNode first = get(path + "&limit=1", user1Auth);
    assertEquals(2, first.path("totalCount").asInt(), first.toString());
    assertEquals("[\"" + tag + "-Private\"]", first.path("termSources").toString());

    JsonNode reader = get(path, user2Auth);
    assertEquals(1, reader.path("totalCount").asInt(), reader.toString());
    assertEquals("[\"" + tag + "-Shared\"]", reader.path("termSources").toString());

    assertEquals(Set.of(privateIri), resourceIds(get("/search?limit=5&term_source=" + tag + "-Private", user1Auth)));
    assertEquals(Set.of(sharedIri), resourceIds(get("/search?limit=5&term_source=" + tag + "-Shared", user2Auth)));
  }

  private static void citeVocabulary(String valueConstraintIri, String vocabulary) throws Exception {
    String documentId = valueConstraintDocumentId(valueConstraintIri);
    var document = openSearch.get(new org.opensearch.action.get.GetRequest(INDEX_NAME, documentId),
        RequestOptions.DEFAULT).getSourceAsMap();
    document.put("possibleValues", Map.of("termSources", List.of(vocabulary)));
    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
  }

  @Test
  void plainSharingBrowseReturnsOnlyDirectRootsWhileSearchAndFiltersFindDescendants() throws Exception {
    String tag = "directroot" + UUID.randomUUID().toString().replace("-", "");
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var reader = TestAuthUtil.getTestUser2(cedarConfig);
    var ownerContext = CedarRequestContextFactory.fromUser(owner);
    var folders = CedarDataServices.getInstance().getFolderServiceSession(ownerContext);
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(ownerContext);
    var homeId = folders.findHomeFolderOf().getResourceId();
    String catId = categories.createCategory(categories.getRootCategory().getResourceId(), "DR " + tag, "d", null).getId();

    // 1. Folder shared directly with everybody + descendant value constraint inside it (no direct grant).
    var pubFolderId = createSubfolder(folders, homeId, tag + " Public Folder");
    String everybodyId = CedarDataServices.getInstance().getGroupServiceSession(ownerContext)
        .findGroupByName(cedarConfig.getFolderStructureConfig().getEverybodyGroup().getName()).getId();
    var pubPermReq = new ResourcePermissionsRequest();
    pubPermReq.setOwner(new ResourcePermissionUser(owner.getId()));
    pubPermReq.getGroupPermissions().add(
        new org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroupPermissionPair(
            new org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroup(everybodyId),
            ResourceRole.VIEWER));
    assertFalse(CedarDataServices.getInstance().getResourcePermissionServiceSession(ownerContext)
        .updateResourcePermissions(pubFolderId, pubPermReq).isError());

    Map<String, Object> pubFolderInfo = new LinkedHashMap<>();
    pubFolderInfo.put("@id", pubFolderId.getId());
    pubFolderInfo.put("resourceType", "folder");
    pubFolderInfo.put("schema:name", tag + " Public Folder");
    pubFolderInfo.put("ownedBy", owner.getId());
    pubFolderInfo.put("everybodyPermission", "read");
    pubFolderInfo.put("isUserHome", false);
    openSearch.index(new IndexRequest(INDEX_NAME).id(pubFolderId.getId()).source(Map.of(
        "cid", pubFolderId.getId(), "summaryText", tag + " Public Folder",
        "users", List.of(readKey(owner.getId())), "directUsers", List.of(),
        "computedEverybodyPermission", "read",
        "ancestorFolderIds", List.of(homeId.getId()), "info", pubFolderInfo)), RequestOptions.DEFAULT);

    String pubChildIri = newValueConstraintIri();
    String pubChildDocId = valueConstraintDocumentId(pubChildIri);
    FolderServerArtifact pubChild = ValueConstraintOpenSearchFixtures.newGraphValueConstraint(
        pubChildIri, tag + " Public Descendant", "1.0.0", BiboStatus.PUBLISHED);
    org.junit.jupiter.api.Assertions.assertNotNull(folders.createResourceAsChildOfId(pubChild, pubFolderId));
    org.junit.jupiter.api.Assertions.assertTrue(categories.attachCategoryToArtifact(
        org.metadatacenter.id.CedarCategoryId.build(catId), CedarValueConstraintId.build(pubChildIri)));
    Map<String, Object> pubChildInfo = new LinkedHashMap<>();
    pubChildInfo.put("@id", pubChildIri);
    pubChildInfo.put("resourceType", CedarResourceType.VALUE_CONSTRAINT.getValue());
    pubChildInfo.put("schema:name", tag + " Public Descendant");
    pubChildInfo.put("datatype", "xsd:string");
    pubChildInfo.put("pav:version", "1.0.0");
    pubChildInfo.put("bibo:status", "bibo:published");
    pubChildInfo.put("ownedBy", owner.getId());
    pubChildInfo.put("isUserHome", false);
    openSearch.index(new IndexRequest(INDEX_NAME).id(pubChildDocId).source(Map.of(
        "cid", pubChildIri, "summaryText", tag + " Public Descendant",
        "users", List.of(readKey(owner.getId())), "directUsers", List.of(),
        "computedEverybodyPermission", "read",
        "categories", List.of(catId),
        "ancestorFolderIds", List.of(homeId.getId(), pubFolderId.getId()),
        "possibleValues", Map.of("termSources", List.of("DRPUB"), "answersExpanded", true),
        "info", pubChildInfo)), RequestOptions.DEFAULT);

    // 2. Folder shared directly with user2 + descendant value constraint inside it (inherits from folder only).
    var meFolderId = createSubfolder(folders, homeId, tag + " SharedMe Folder");
    setReaderGrantForFolder(meFolderId, true);
    Map<String, Object> meFolderInfo = new LinkedHashMap<>();
    meFolderInfo.put("@id", meFolderId.getId());
    meFolderInfo.put("resourceType", "folder");
    meFolderInfo.put("schema:name", tag + " SharedMe Folder");
    meFolderInfo.put("ownedBy", owner.getId());
    meFolderInfo.put("isUserHome", false);
    openSearch.index(new IndexRequest(INDEX_NAME).id(meFolderId.getId()).source(Map.of(
        "cid", meFolderId.getId(), "summaryText", tag + " SharedMe Folder",
        "users", List.of(readKey(owner.getId()), readKey(reader.getId())),
        "directUsers", List.of(readKey(reader.getId())),
        "ancestorFolderIds", List.of(homeId.getId()), "info", meFolderInfo)), RequestOptions.DEFAULT);

    String meChildIri = newValueConstraintIri();
    String meChildDocId = valueConstraintDocumentId(meChildIri);
    FolderServerArtifact meChild = ValueConstraintOpenSearchFixtures.newGraphValueConstraint(
        meChildIri, tag + " SharedMe Descendant", "1.0.0", BiboStatus.PUBLISHED);
    org.junit.jupiter.api.Assertions.assertNotNull(folders.createResourceAsChildOfId(meChild, meFolderId));
    org.junit.jupiter.api.Assertions.assertTrue(categories.attachCategoryToArtifact(
        org.metadatacenter.id.CedarCategoryId.build(catId), CedarValueConstraintId.build(meChildIri)));
    Map<String, Object> meChildInfo = new LinkedHashMap<>();
    meChildInfo.put("@id", meChildIri);
    meChildInfo.put("resourceType", CedarResourceType.VALUE_CONSTRAINT.getValue());
    meChildInfo.put("schema:name", tag + " SharedMe Descendant");
    meChildInfo.put("datatype", "xsd:string");
    meChildInfo.put("pav:version", "1.0.0");
    meChildInfo.put("bibo:status", "bibo:published");
    meChildInfo.put("ownedBy", owner.getId());
    meChildInfo.put("isUserHome", false);
    openSearch.index(new IndexRequest(INDEX_NAME).id(meChildDocId).source(Map.of(
        "cid", meChildIri, "summaryText", tag + " SharedMe Descendant",
        "users", List.of(readKey(owner.getId()), readKey(reader.getId())),
        "directUsers", List.of(),
        "categories", List.of(catId),
        "ancestorFolderIds", List.of(homeId.getId(), meFolderId.getId()),
        "possibleValues", Map.of("termSources", List.of("DRME"), "answersExpanded", true),
        "info", meChildInfo)), RequestOptions.DEFAULT);
    refresh();

    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      // Plain shared-with-everybody browse returns the directly shared folder and NOT its descendant.
      Set<String> pubBrowse = resourceIds(get(route + "sharing=shared-with-everybody&limit=200", user2Auth));
      org.junit.jupiter.api.Assertions.assertTrue(pubBrowse.contains(pubFolderId.getId()), route + ": " + pubBrowse);
      assertFalse(pubBrowse.contains(pubChildIri), route + " must not flatten shared-with-everybody descendant");

      // Basic toolbar filters stay in direct sharing-root mode.
      Set<String> pubBrowseTyped = resourceIds(get(
          route + "sharing=shared-with-everybody&resource_types=value-constraint&version=all&limit=200", user2Auth));
      assertFalse(pubBrowseTyped.contains(pubChildIri), route + " toolbar filter must stay in direct root mode");

      // Text search, q=*, category_id, term_source, and datatype find descendants inside shared-with-everybody folders.
      assertEquals(Set.of(pubFolderId.getId(), pubChildIri),
          resourceIds(get(route + "sharing=shared-with-everybody&q=" + enc(tag) + "&limit=50", user2Auth)), route);
      org.junit.jupiter.api.Assertions.assertTrue(
          resourceIds(get(route + "sharing=shared-with-everybody&q=*&limit=200", user2Auth)).contains(pubChildIri), route);
      assertEquals(Set.of(pubChildIri),
          resourceIds(get(route + "sharing=shared-with-everybody&category_id=" + enc(catId) + "&limit=50", user2Auth)), route);
      assertEquals(Set.of(pubChildIri),
          resourceIds(get(route + "sharing=shared-with-everybody&term_source=DRPUB&limit=50", user2Auth)), route);
      org.junit.jupiter.api.Assertions.assertTrue(
          resourceIds(get(route + "sharing=shared-with-everybody&datatype=xsd:string&limit=200", user2Auth)).contains(pubChildIri), route);

      // Plain shared-with-me browse returns the directly shared folder and NOT its descendant.
      Set<String> meBrowse = resourceIds(get(route + "sharing=shared-with-me&limit=200", user2Auth));
      org.junit.jupiter.api.Assertions.assertTrue(meBrowse.contains(meFolderId.getId()), route + ": " + meBrowse);
      assertFalse(meBrowse.contains(meChildIri), route + " must not flatten shared-with-me descendant");

      // Basic toolbar filters stay in direct sharing-root mode.
      Set<String> meBrowseTyped = resourceIds(get(
          route + "sharing=shared-with-me&resource_types=value-constraint&version=all&limit=200", user2Auth));
      assertFalse(meBrowseTyped.contains(meChildIri), route + " toolbar filter must stay in direct root mode");

      // Text search, q=*, category_id, term_source, and datatype find descendants inside shared-with-me folders.
      assertEquals(Set.of(meFolderId.getId(), meChildIri),
          resourceIds(get(route + "sharing=shared-with-me&q=" + enc(tag) + "&limit=50", user2Auth)), route);
      org.junit.jupiter.api.Assertions.assertTrue(
          resourceIds(get(route + "sharing=shared-with-me&q=*&limit=200", user2Auth)).contains(meChildIri), route);
      assertEquals(Set.of(meChildIri),
          resourceIds(get(route + "sharing=shared-with-me&category_id=" + enc(catId) + "&limit=50", user2Auth)), route);
      assertEquals(Set.of(meChildIri),
          resourceIds(get(route + "sharing=shared-with-me&term_source=DRME&limit=50", user2Auth)), route);
      org.junit.jupiter.api.Assertions.assertTrue(
          resourceIds(get(route + "sharing=shared-with-me&datatype=xsd:string&limit=200", user2Auth)).contains(meChildIri), route);
    }

    // Continuation from plain sharing-root browse cannot be replayed in descendant-search mode (q=*).
    JsonNode browsePage = get("/search-deep?sharing=shared-with-everybody&limit=1&continuation=start", user2Auth);
    String token = browsePage.path("continuation").asText("");
    assertFalse(token.isBlank(), browsePage.toString());
    get("/search-deep?sharing=shared-with-everybody&q=*&limit=1&continuation=" + enc(token), user2Auth, 400);
  }

  private static String newValueConstraintIri() {
    return cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
  }

  private static String valueConstraintDocumentId(String cedarId) {
    return cedarConfig.getLinkedDataUtil().getUUID(cedarId, CedarResourceType.VALUE_CONSTRAINT);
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

  private static String indexAnswer(String template, String name, List<Boolean> values, boolean typed) throws Exception {
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var folders = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(owner));
    String id = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE);
    var instance = new FolderServerInstance();
    instance.setId(id);
    instance.setName(name);
    instance.setIsBasedOn(CedarTemplateId.build(template));
    org.junit.jupiter.api.Assertions.assertNotNull(
        folders.createResourceAsChildOfId(instance, folders.findHomeFolderOf().getResourceId()));
    Map<String, Object> document = new LinkedHashMap<>();
    document.put("cid", id);
    document.put("summaryText", name);
    document.put("users", List.of(readKey(owner.getId())));
    document.put("info", Map.of("@id", id, "resourceType", "instance", "schema:name", name,
        "schema:isBasedOn", template, "ownedBy", owner.getId()));
    if (typed) {
      document.put("booleanTemplate", template);
      document.put("booleanAnswers", List.of(
          Map.of("path", "/Samples/Frozen", "values", values),
          Map.of("path", "/Samples/Other", "values", List.of(false))));
    }
    openSearch.index(new IndexRequest(INDEX_NAME).id(id).source(document), RequestOptions.DEFAULT);
    return id;
  }

  @Test
  void booleanFilterCountsRecordsUnderOneTemplateAndPathAndPreservesAuthorization() throws Exception {
    String template = templateIri(PRIVATE_ID);
    String yes = indexAnswer(template, "Yes", List.of(true), true);
    String no = indexAnswer(template, "No", List.of(false), true);
    String both = indexAnswer(template, "Mixed", List.of(false, true), true);
    String blank = indexAnswer(template, "Empty", List.of(), true);
    indexAnswer(template, "Not indexed yet", List.of(), false);
    indexAnswer(templateIri(SHARED_ID), "Another template", List.of(false), true);
    refresh();
    String query = "is_based_on=" + enc(template) + "&boolean_path=" + enc("/Samples/Frozen") + "&boolean_answer=";
    for (String endpoint : List.of("/search?", "/search-deep?")) {
      String url = endpoint + query;
      assertEquals(Set.of(no, both), resourceIds(get(url + "false", user1Auth)));
      assertEquals(Set.of(yes, both), resourceIds(get(url + "true", user1Auth)));
      assertEquals(Set.of(yes, no, both), resourceIds(get(url + "answered", user1Auth)));
      assertEquals(Set.of(blank), resourceIds(get(url + "unanswered", user1Auth)));
      // is_based_on + boolean_* now composes freely with text q and multiple boolean_path/boolean_answer pairs.
      assertEquals(Set.of(both), resourceIds(get(url + "false&q=Mixed", user1Auth)));
      assertEquals(Set.of(no, both), resourceIds(get(url + "false&boolean_path=" + enc("/Samples/Other")
          + "&boolean_answer=false", user1Auth)));
      assertEquals(Set.of(), resourceIds(get(url + "false&boolean_path=" + enc("/Samples/Other")
          + "&boolean_answer=true", user1Auth)));
      assertEquals(0, get(url + "false", user2Auth).path("totalCount").asInt(-1));
      assertEquals(2, get(url + "false&limit=1&offset=1", user1Auth).path("totalCount").asInt(-1));
      for (String invalid : List.of("boolean_answer=false", "boolean_path=/missing", query + "0",
          query + "true&boolean_path=/other", query + "false&boolean_answer=true",
          query + "false&is_based_on=" + enc(template), query.replace("Frozen", "Bad~3") + "true")) {
        get(endpoint + invalid, user1Auth, 400);
      }
    }
    String prefix = "/search-deep?" + query + "false&limit=1&continuation=";
    JsonNode first = get(prefix + "start", user1Auth);
    assertEquals(2, first.path("totalCount").asInt(-1));
    String token = enc(first.path("continuation").asText());
    get(prefix.replace("false", "true") + token, user1Auth, 400);
    get(prefix.replace("Frozen", "Other") + token, user1Auth, 400);
    get(prefix.replace(enc(template), enc(templateIri(SHARED_ID))) + token, user1Auth, 400);
    var ids = resourceIds(first);
    ids.addAll(resourceIds(get(prefix + token, user1Auth)));
    assertEquals(Set.of(no, both), ids);
  }

  // ── V1 REST Search query parameters over HTTP (/search and /search-deep) ────

  @Test
  void qFieldsTargetsNameDescriptionAndIdentifierAndValidatesInput() throws Exception {
    String token = "qfieldprobe" + UUID.randomUUID().toString().replace("-", "");
    String inName = indexRichTemplate("qf-name-" + token, token + " Alpha", "plain desc", "ID-AAA",
        "1.0.0", "bibo:draft", "2025-02-01T00:00:00Z", null, null, null, false, List.of());
    String inDesc = indexRichTemplate("qf-desc-" + token, "Beta Title", "contains " + token + " here", "ID-BBB",
        "1.0.0", "bibo:draft", "2025-02-01T00:00:00Z", null, null, null, false, List.of());
    String inIdent = indexRichTemplate("qf-id-" + token, "Gamma Title", "plain desc", "urn:cadsr:" + token,
        "1.0.0", "bibo:draft", "2025-02-01T00:00:00Z", null, null, null, false, List.of());
    refresh();

    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      assertEquals(Set.of(inName), resourceIds(get(route + "q=" + enc(token) + "&q_fields=name&limit=10", user1Auth)));
      assertEquals(Set.of(inDesc), resourceIds(get(route + "q=" + enc(token) + "&q_fields=description&limit=10", user1Auth)));
      assertEquals(Set.of(inIdent), resourceIds(get(route + "q=" + enc(token) + "&q_fields=identifier&limit=10", user1Auth)));
      assertEquals(Set.of(inName, inIdent),
          resourceIds(get(route + "q=" + enc(token) + "&q_fields=name,identifier&limit=10", user1Auth)));
      assertEquals(Set.of(inName, inDesc),
          resourceIds(get(route + "q=" + enc(token) + "&q_fields=name&q_fields=description&limit=10", user1Auth)));
      get(route + "q=" + enc(token) + "&q_fields=unknown", user1Auth, 400);
      get(route + "q=" + enc(token) + "&q_fields=", user1Auth, 400);
    }

    // Paging links forward q_fields and continuation rejects changing q_fields.
    JsonNode page1 = get("/search?q=" + enc(token) + "&q_fields=name,description&sort=name&limit=1", user1Auth);
    assertEquals(2, page1.path("totalCount").asInt());
    URI next = URI.create(page1.path("paging").path("next").asText());
    org.junit.jupiter.api.Assertions.assertTrue(next.getRawQuery().contains("q_fields="), next.toString());
    JsonNode page2 = get(next.getRawPath() + "?" + next.getRawQuery(), user1Auth);
    assertEquals(Set.of(inName, inDesc), union(resourceIds(page1), resourceIds(page2)));

    JsonNode deep1 = get("/search-deep?q=" + enc(token) + "&q_fields=name,description&limit=1&continuation=start", user1Auth);
    String cont = deep1.path("continuation").asText();
    assertFalse(cont.isBlank());
    get("/search-deep?q=" + enc(token) + "&q_fields=name&limit=1&continuation=" + enc(cont), user1Auth, 400);
  }

  @Test
  void optionAVersionRangesAndVersionSortWorkOverHttpAndRefuseInvalidInputs() throws Exception {
    String tag = "verprobe" + UUID.randomUUID().toString().replace("-", "");
    String v001 = indexRichTemplate("ver-001-" + tag, tag + " 001", "d", null, "0.0.1", "bibo:draft",
        "2025-03-01T00:00:00Z", null, null, null, false, List.of());
    String v099 = indexRichTemplate("ver-099-" + tag, tag + " 099", "d", null, "0.9.9", "bibo:published",
        "2025-03-01T00:00:00Z", null, null, null, false, List.of());
    String v100 = indexRichTemplate("ver-100-" + tag, tag + " 100", "d", null, "1.0.0", "bibo:published",
        "2025-03-01T00:00:00Z", null, null, null, false, List.of());
    String v120 = indexRichTemplate("ver-120-" + tag, tag + " 120", "d", null, "1.2.0", "bibo:published",
        "2025-03-01T00:00:00Z", null, null, null, false, List.of());
    String v1100 = indexRichTemplate("ver-1100-" + tag, tag + " 1100", "d", null, "1.10.0", "bibo:published",
        "2025-03-01T00:00:00Z", null, null, null, false, List.of());
    String v200 = indexRichTemplate("ver-200-" + tag, tag + " 200", "d", null, "2.0.0", "bibo:published",
        "2025-03-01T00:00:00Z", null, null, null, false, List.of());
    String unversionedInstance = indexAnswer(v100, tag + " unversioned instance", List.of(true), true);
    refresh();

    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      // Option A: min_version=1&max_version=1 matches all 1.x.x and excludes 0.x, 2.x, and unversioned instances.
      assertEquals(Set.of(v100, v120, v1100),
          resourceIds(get(route + "q=" + enc(tag) + "&version=all&min_version=1&max_version=1&limit=20", user1Auth)));
      // max_version=0 matches all pre-1.0 versions.
      assertEquals(Set.of(v001, v099),
          resourceIds(get(route + "q=" + enc(tag) + "&version=all&max_version=0&limit=20", user1Auth)));
      // Minor-level and exact-patch bounds.
      assertEquals(Set.of(v120, v1100),
          resourceIds(get(route + "q=" + enc(tag) + "&version=all&min_version=1.2&max_version=1.10&limit=20", user1Auth)));
      assertEquals(Set.of(v120),
          resourceIds(get(route + "q=" + enc(tag) + "&version=all&min_version=1.2.0&max_version=1.2.0&limit=20", user1Auth)));

      // Numeric semantic sort by version and -version (missing unversioned instance last).
      List<String> asc = orderedIds(get(route + "q=" + enc(tag) + "&version=all&sort=version&limit=20", user1Auth));
      assertEquals(List.of(v001, v099, v100, v120, v1100, v200, unversionedInstance), asc);
      List<String> desc = orderedIds(get(route + "q=" + enc(tag) + "&version=all&sort=-version&limit=20", user1Auth));
      assertEquals(List.of(v200, v1100, v120, v100, v099, v001, unversionedInstance), desc);

      // 400 validation refusals.
      for (String bad : List.of("min_version=01", "min_version=abc", "max_version=1.2.3.4",
          "min_version=2&max_version=1", "min_version=1&id=" + enc(v100),
          "min_version=1&is_based_on=" + enc(v100), "min_version=1&mode=special-folders")) {
        get(route + bad, user1Auth, 400);
      }
    }

    // Paging links forward min_version/max_version and continuation rejects changing them.
    JsonNode page1 = get("/search?q=" + enc(tag) + "&version=all&min_version=1&max_version=1&sort=version&limit=1", user1Auth);
    assertEquals(3, page1.path("totalCount").asInt());
    URI next = URI.create(page1.path("paging").path("next").asText());
    org.junit.jupiter.api.Assertions.assertTrue(next.getRawQuery().contains("min_version=1"), next.toString());
    org.junit.jupiter.api.Assertions.assertTrue(next.getRawQuery().contains("max_version=1"), next.toString());
    JsonNode page2 = get(next.getRawPath() + "?" + next.getRawQuery(), user1Auth);
    assertEquals(List.of(v120), orderedIds(page2));

    JsonNode deep1 = get("/search-deep?q=" + enc(tag) + "&version=all&min_version=1&max_version=1&limit=1&continuation=start", user1Auth);
    String cont = deep1.path("continuation").asText();
    get("/search-deep?q=" + enc(tag) + "&version=all&min_version=1&max_version=2&limit=1&continuation=" + enc(cont), user1Auth, 400);
  }

  @Test
  void createdDateBoundsOwnedByCreatedByAndMultiCategoryFiltersWorkEndToEnd() throws Exception {
    String tag = "meta1probe" + UUID.randomUUID().toString().replace("-", "");
    String user1Id = TestAuthUtil.getTestUser1(cedarConfig).getId();
    String user2Id = TestAuthUtil.getTestUser2(cedarConfig).getId();
    String user2Uuid = user2Id.substring(user2Id.lastIndexOf('/') + 1);

    var ctx = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(ctx);
    var root = categories.getRootCategory().getResourceId();
    String catA = categories.createCategory(root, "CatA " + tag, "V1 test", null).getId();
    String catB = categories.createCategory(root, "CatB " + tag, "V1 test", null).getId();

    String tEarlyCatA = indexRichTemplate("m1-a-" + tag, tag + " EarlyA", "d", null, "1.0.0", "bibo:draft",
        "2025-01-10T00:00:00Z", user1Id, user1Id, List.of(catA), false, List.of(readKey(user2Id)));
    String tMidCatAB = indexRichTemplate("m1-ab-" + tag, tag + " MidAB", "d", null, "1.0.0", "bibo:draft",
        "2025-06-15T12:00:00Z", user1Id, user2Id, List.of(catA, catB), false, List.of(readKey(user2Id)));
    String tLateCatB = indexRichTemplate("m1-b-" + tag, tag + " LateB", "d", null, "1.0.0", "bibo:draft",
        "2025-11-20T00:00:00Z", user2Id, user2Id, List.of(catB), false, List.of(readKey(user2Id)));
    refresh();

    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      // created_after (inclusive) / created_before (exclusive)
      assertEquals(Set.of(tMidCatAB), resourceIds(get(route + "q=" + enc(tag)
          + "&created_after=2025-06-15T12:00:00Z&created_before=2025-11-20T00:00:00Z&limit=20", user1Auth)));
      assertEquals(Set.of(tEarlyCatA, tMidCatAB), resourceIds(get(route + "q=" + enc(tag)
          + "&created_before=2025-11-20T00:00:00Z&limit=20", user1Auth)));
      get(route + "created_after=2025-06-01T00:00:00Z&created_before=2025-01-01T00:00:00Z", user1Auth, 400);
      get(route + "created_after=1700000000000", user1Auth, 400);
      get(route + "created_after=2025-01-01T00:00:00Z&mode=special-folders", user1Auth, 400);

      // owned_by & created_by (me, UUID, users/<uuid>, full IRI, comma-separated OR)
      assertEquals(Set.of(tEarlyCatA, tMidCatAB),
          resourceIds(get(route + "q=" + enc(tag) + "&owned_by=me&limit=20", user1Auth)));
      assertEquals(Set.of(tLateCatB),
          resourceIds(get(route + "q=" + enc(tag) + "&owned_by=" + enc("users/" + user2Uuid) + "&limit=20", user1Auth)));
      assertEquals(Set.of(tEarlyCatA, tMidCatAB, tLateCatB),
          resourceIds(get(route + "q=" + enc(tag) + "&owned_by=" + enc("me," + user2Uuid) + "&limit=20", user1Auth)));
      assertEquals(Set.of(tMidCatAB, tLateCatB),
          resourceIds(get(route + "q=" + enc(tag) + "&created_by=" + enc(user2Id) + "&limit=20", user1Auth)));
      assertEquals(Set.of(tEarlyCatA),
          resourceIds(get(route + "q=" + enc(tag) + "&created_by=me&limit=20", user1Auth)));
      get(route + "owned_by=not-a-uuid", user1Auth, 400);
      get(route + "created_by=me&id=" + enc(tEarlyCatA), user1Auth, 400);
      get(route + "owned_by=me&mode=special-folders", user1Auth, 400);

      // Multi-category_id + category_match (any vs all) + single-category metadata
      assertEquals(Set.of(tEarlyCatA, tMidCatAB, tLateCatB), resourceIds(get(route + "q=" + enc(tag)
          + "&category_id=" + enc(catA) + "&category_id=" + enc(catB) + "&limit=20", user1Auth)));
      assertEquals(Set.of(tMidCatAB), resourceIds(get(route + "q=" + enc(tag)
          + "&category_id=" + enc(catA) + "&category_id=" + enc(catB) + "&category_match=all&limit=20", user1Auth)));
      assertEquals(Set.of(tMidCatAB), resourceIds(get(route + "q=" + enc(tag)
          + "&category_id=" + enc(catA + "," + catB) + "&category_match=all&limit=20", user1Auth)));
      JsonNode singleCat = get(route + "category_id=" + enc(catA) + "&limit=20", user1Auth);
      assertEquals("CatA " + tag, singleCat.path("categoryName").asText());
      get(route + "category_id=" + enc(catA) + "&category_match=xor", user1Auth, 400);
      get(route + "category_id=not-a-uri", user1Auth, 400);
    }

    // Continuation rejects changing created_after, owned_by, created_by, or category_match.
    JsonNode deep = get("/search-deep?q=" + enc(tag)
        + "&created_after=2025-01-01T00:00:00Z&owned_by=" + enc("me," + user2Uuid)
        + "&category_id=" + enc(catA) + "&category_id=" + enc(catB) + "&category_match=any&limit=1&continuation=start",
        user1Auth);
    String cont = deep.path("continuation").asText();
    assertFalse(cont.isBlank());
    get("/search-deep?q=" + enc(tag)
        + "&created_after=2025-02-01T00:00:00Z&owned_by=" + enc("me," + user2Uuid)
        + "&category_id=" + enc(catA) + "&category_id=" + enc(catB) + "&category_match=any&limit=1&continuation=" + enc(cont),
        user1Auth, 400);
    get("/search-deep?q=" + enc(tag)
        + "&created_after=2025-01-01T00:00:00Z&owned_by=me"
        + "&category_id=" + enc(catA) + "&category_id=" + enc(catB) + "&category_match=any&limit=1&continuation=" + enc(cont),
        user1Auth, 400);
    get("/search-deep?q=" + enc(tag)
        + "&created_after=2025-01-01T00:00:00Z&owned_by=" + enc("me," + user2Uuid)
        + "&category_id=" + enc(catA) + "&category_id=" + enc(catB) + "&category_match=all&limit=1&continuation=" + enc(cont),
        user1Auth, 400);
  }

  @Test
  void terminologySourceSystemRuleKindUncappedValueCountAndSummaryProjectionWorkOverHttp() throws Exception {
    String tag = "termprobe" + UUID.randomUUID().toString().replace("-", "");
    String vcEnum = indexRichValueConstraint(tag + " Enum", "iri",
        List.of("HP"), List.of("bioportal"), List.of("enumerated"), 2, true);
    String vcWholeNcit = indexRichValueConstraint(tag + " WholeNCIT", "iri",
        List.of("NCIT"), List.of("bioportal"), List.of("ontology"), 25_000, false);
    String vcFhirBranch = indexRichValueConstraint(tag + " FhirBranch", "iri",
        List.of("LOINC"), List.of("fhir"), List.of("branch"), 45, true);
    refresh();

    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      // Case-insensitive term_source matches unexpanded whole-ontology constraints and returns their rule metadata.
      JsonNode ncit = get(route + "q=" + enc(tag) + "&term_source=ncit&limit=10", user1Auth);
      assertEquals(Set.of(vcWholeNcit), resourceIds(ncit));
      JsonNode hit = ncit.path("resources").get(0);
      assertEquals(List.of("NCIT"),
          java.util.stream.StreamSupport.stream(hit.path("termSources").spliterator(), false).map(JsonNode::asText).toList());
      assertEquals("ontology", hit.at("/ruleKinds/0").asText());
      assertFalse(hit.path("answersExpanded").asBoolean(true));
      assertEquals(25_000, hit.path("valueCount").asInt());

      // Uncapped totals > 1,000 work with min_values.
      assertEquals(Set.of(vcWholeNcit),
          resourceIds(get(route + "q=" + enc(tag) + "&min_values=5000&limit=10", user1Auth)));

      // source_system and rule_kind filters (single and multi).
      assertEquals(Set.of(vcFhirBranch),
          resourceIds(get(route + "q=" + enc(tag) + "&source_system=FHIR&limit=10", user1Auth)));
      assertEquals(Set.of(vcEnum, vcWholeNcit, vcFhirBranch),
          resourceIds(get(route + "q=" + enc(tag) + "&source_system=bioportal,fhir&limit=10", user1Auth)));
      assertEquals(Set.of(vcWholeNcit),
          resourceIds(get(route + "q=" + enc(tag) + "&rule_kind=ontology&limit=10", user1Auth)));
      assertEquals(Set.of(vcEnum, vcFhirBranch),
          resourceIds(get(route + "q=" + enc(tag) + "&rule_kind=enumerated,branch&limit=10", user1Auth)));

      // 400 validation & conflict refusals.
      for (String bad : List.of("term_source=NCIT*", "source_system=", "rule_kind=bogus",
          "term_source=NCIT&id=" + enc(vcEnum), "term_source=NCIT&is_based_on=" + enc(templateIri(PRIVATE_ID)),
          "term_source=NCIT&mode=special-folders", "source_system=fhir&is_based_on=" + enc(templateIri(PRIVATE_ID)),
          "rule_kind=ontology&is_based_on=" + enc(templateIri(PRIVATE_ID)))) {
        get(route + bad, user1Auth, 400);
      }
    }

    // Continuation rejects changing term_source, source_system, or rule_kind.
    JsonNode deep = get("/search-deep?q=" + enc(tag)
        + "&source_system=bioportal,fhir&rule_kind=enumerated,branch,ontology&limit=1&continuation=start", user1Auth);
    String cont = deep.path("continuation").asText();
    assertFalse(cont.isBlank());
    get("/search-deep?q=" + enc(tag)
        + "&source_system=fhir&rule_kind=enumerated,branch,ontology&limit=1&continuation=" + enc(cont), user1Auth, 400);
    get("/search-deep?q=" + enc(tag)
        + "&source_system=bioportal,fhir&rule_kind=ontology&limit=1&continuation=" + enc(cont), user1Auth, 400);
  }

  @Test
  void folderIdZeroLeakageIsOpenDirectAndInheritedAndComposableIsBasedOnWorkOverHttp() throws Exception {
    String tag = "folderopen" + UUID.randomUUID().toString().replace("-", "");
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var reader = TestAuthUtil.getTestUser2(cedarConfig);
    var folders = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(owner));
    var homeId = folders.findHomeFolderOf().getResourceId();

    var parentFolderId = createSubfolder(folders, homeId, tag + " parent");
    setReaderGrantForFolder(parentFolderId, true);
    var childFolderId = createSubfolder(folders, parentFolderId, tag + " child");
    var privateFolderId = createSubfolder(folders, homeId, tag + " private");
    var missingFolderId = cedarConfig.getLinkedDataUtil()
        .buildNewLinkedDataIdObject(org.metadatacenter.id.CedarFolderId.class);
    var openFolderId = createSubfolder(folders, homeId, tag + " open");
    org.junit.jupiter.api.Assertions.assertTrue(folders.setOpen(openFolderId));
    var subUnderOpenId = createSubfolder(folders, openFolderId, tag + " sub-open");

    String tInside = indexRichTemplate("fo-in-" + tag, tag + " Inside", "d", null, "1.0.0", "bibo:draft",
        "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false, List.of(readKey(reader.getId())),
        List.of(homeId.getId(), parentFolderId.getId(), childFolderId.getId()), false);
    String tSecret = indexRichTemplate("fo-sec-" + tag, tag + " Secret", "d", null, "1.0.0", "bibo:draft",
        "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false, List.of(),
        List.of(homeId.getId(), privateFolderId.getId()), false);
    // Directly shared artifact beneath privateFolderId (user2 has READ on the artifact, NOT on privateFolderId).
    String tDirectlySharedUnderPrivate = indexRichTemplate("fo-dsh-" + tag, tag + " DirectUnderPrivate", "d", null,
        "1.0.0", "bibo:draft", "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false,
        List.of(readKey(reader.getId())), List.of(homeId.getId(), privateFolderId.getId()), false);
    String tInheritedOpen = indexRichTemplate("fo-inh-" + tag, tag + " InheritedOpen", "d", null, "1.0.0", "bibo:published",
        "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false, List.of(readKey(reader.getId())),
        List.of(homeId.getId(), openFolderId.getId(), subUnderOpenId.getId()), true);
    String tDirectOpen = indexRichTemplate("fo-dir-" + tag, tag + " DirectOpen", "d", null, "1.0.0", "bibo:published",
        "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), true, List.of(readKey(reader.getId())),
        List.of(homeId.getId()), true);

    // Composable is_based_on instance inside childFolderId with open status, category, and 2 boolean answers.
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(CedarRequestContextFactory.fromUser(owner));
    String instCat = categories.createCategory(categories.getRootCategory().getResourceId(), "InstCat " + tag, "d", null).getId();
    String instMatch = indexRichInstance(tInside, tag + " MatchInst", owner.getId(), owner.getId(),
        "2025-07-01T00:00:00Z", List.of(instCat), List.of(homeId.getId(), parentFolderId.getId(), childFolderId.getId()),
        true, List.of(readKey(reader.getId())), true, false);
    String instOther = indexRichInstance(tInside, tag + " OtherInst", owner.getId(), owner.getId(),
        "2025-04-01T00:00:00Z", List.of(), List.of(homeId.getId()), false, List.of(readKey(reader.getId())),
        true, true);
    refresh();

    String adminAuth = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
    String parentUuid = parentFolderId.getId().substring(parentFolderId.getId().lastIndexOf('/') + 1);
    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      // Unscoped search finds the directly shared artifact, proving user2's direct grant is active.
      org.junit.jupiter.api.Assertions.assertTrue(
          resourceIds(get(route + "q=" + enc(tag) + "&limit=20", user2Auth)).contains(tDirectlySharedUnderPrivate),
          route + " unscoped search should return directly shared artifact");

      // Recursive folder_id accepts UUID, folders/<uuid>, and full IRI when user2 can read parentFolderId.
      assertEquals(Set.of(tInside, instMatch),
          resourceIds(get(route + "q=" + enc(tag) + "&folder_id=" + enc(parentUuid) + "&limit=20", user2Auth)));
      assertEquals(Set.of(tInside, instMatch),
          resourceIds(get(route + "q=" + enc(tag) + "&folder_id=" + enc("folders/" + parentUuid) + "&limit=20", user2Auth)));
      assertEquals(Set.of(tInside, instMatch),
          resourceIds(get(route + "q=" + enc(tag) + "&folder_id=" + enc(parentFolderId.getId()) + "&limit=20", user2Auth)));

      // CRITICAL #1: privateFolderId must return 0 hits (NOT tDirectlySharedUnderPrivate!) and MUST be
      // indistinguishable from a missing folder ID for user2, while owner and admin (READ_NOT_READABLE_NODE) see both.
      JsonNode privateResp = get(route + "folder_id=" + enc(privateFolderId.getId()) + "&limit=20", user2Auth);
      JsonNode missingResp = get(route + "folder_id=" + enc(missingFolderId.getId()) + "&limit=20", user2Auth);
      assertEquals(0, privateResp.path("totalCount").asInt(), privateResp.toString());
      assertEquals(Set.of(), resourceIds(privateResp));
      assertFalse(privateResp.has("continuation"), privateResp.toString());
      assertEquals(normalizeFolderId(missingResp, missingFolderId.getId()),
          normalizeFolderId(privateResp, privateFolderId.getId()),
          route + " inaccessible and missing folder_id must return identical empty responses");

      assertEquals(Set.of(tSecret, tDirectlySharedUnderPrivate),
          resourceIds(get(route + "folder_id=" + enc(privateFolderId.getId()) + "&limit=20", user1Auth)));
      assertEquals(Set.of(tSecret, tDirectlySharedUnderPrivate),
          resourceIds(get(route + "folder_id=" + enc(privateFolderId.getId()) + "&limit=20", adminAuth)));

      // is_open=true (direct + inherited) vs is_open=false.
      assertEquals(Set.of(tInheritedOpen, tDirectOpen, instMatch),
          resourceIds(get(route + "q=" + enc(tag) + "&is_open=true&limit=20", user2Auth)));
      assertEquals(Set.of(tInside, tDirectlySharedUnderPrivate, instOther),
          resourceIds(get(route + "q=" + enc(tag) + "&is_open=false&limit=20", user2Auth)));

      // Strict boolean validation on is_open and incompatibility refusals.
      for (String bad : List.of("is_open=yes", "is_open=", "folder_id=bad-folder-id",
          "folder_id=" + enc(parentFolderId.getId()) + "&id=" + enc(tInside),
          "folder_id=" + enc(parentFolderId.getId()) + "&mode=special-folders",
          "is_open=true&id=" + enc(tInside), "is_open=true&mode=special-folders")) {
        get(route + bad, user1Auth, 400);
      }

      // Composable is_based_on with q, category_id, sharing, owned_by, created_by, created_after, folder_id, is_open, and 2 boolean pairs.
      String composed = route + "is_based_on=" + enc(tInside) + "&q=" + enc("MatchInst")
          + "&category_id=" + enc(instCat) + "&sharing=shared-with-me"
          + "&owned_by=" + enc(owner.getId()) + "&created_by=" + enc(owner.getId())
          + "&created_after=2025-06-01T00:00:00Z&folder_id=" + enc(parentFolderId.getId())
          + "&is_open=true&boolean_path=" + enc("/Samples/Frozen") + "&boolean_answer=true"
          + "&boolean_path=" + enc("/Samples/Other") + "&boolean_answer=false&limit=20";
      assertEquals(Set.of(instMatch), resourceIds(get(composed, user2Auth)));

      // is_based_on refuses non-instance resource_types and schema-only parameters with 400.
      for (String bad : List.of(
          "is_based_on=" + enc(tInside) + "&resource_types=template",
          "is_based_on=" + enc(tInside) + "&datatype=iri",
          "is_based_on=" + enc(tInside) + "&value_count=2",
          "is_based_on=" + enc(tInside) + "&min_values=1",
          "is_based_on=" + enc(tInside) + "&max_values=10",
          "is_based_on=" + enc(tInside) + "&term_source=NCIT",
          "is_based_on=" + enc(tInside) + "&source_system=fhir",
          "is_based_on=" + enc(tInside) + "&rule_kind=enumerated",
          "is_based_on=" + enc(tInside) + "&min_version=1",
          "is_based_on=" + enc(tInside) + "&max_version=1",
          "is_based_on=" + enc(tInside) + "&version=latest",
          "is_based_on=" + enc(tInside) + "&publication_status=bibo:published",
          "is_based_on=" + enc(tInside) + "&id=" + enc(instMatch),
          "is_based_on=" + enc(tInside) + "&mode=special-folders")) {
        get(route + bad, user1Auth, 400);
      }
    }

    // Continuation rejects changing folder_id or is_open, and paging links preserve both.
    JsonNode page1 = get("/search?q=" + enc(tag) + "&is_open=true&sort=name&limit=1", user2Auth);
    assertEquals(3, page1.path("totalCount").asInt());
    URI next = URI.create(page1.path("paging").path("next").asText());
    org.junit.jupiter.api.Assertions.assertTrue(next.getRawQuery().contains("is_open=true"), next.toString());
    JsonNode page2 = get(next.getRawPath() + "?" + next.getRawQuery(), user2Auth);
    org.junit.jupiter.api.Assertions.assertTrue(page2.path("paging").path("prev").asText().contains("is_open=true"));

    JsonNode deep = get("/search-deep?q=" + enc(tag) + "&folder_id=" + enc(parentFolderId.getId())
        + "&limit=1&continuation=start", user2Auth);
    String cont = deep.path("continuation").asText();
    assertFalse(cont.isBlank(), deep.toString());
    get("/search-deep?q=" + enc(tag) + "&folder_id=" + enc(openFolderId.getId())
        + "&limit=1&continuation=" + enc(cont), user2Auth, 400);
    get("/search-deep?q=" + enc(tag) + "&folder_id=" + enc(parentFolderId.getId())
        + "&is_open=false&limit=1&continuation=" + enc(cont), user2Auth, 400);

    // Revoking READ on parentFolderId mid-walk must cause the resumed continuation to return 0 hits without running OpenSearch.
    setReaderGrantForFolder(parentFolderId, false);
    try {
      JsonNode revokedResume = get("/search-deep?q=" + enc(tag) + "&folder_id=" + enc(parentFolderId.getId())
          + "&limit=1&continuation=" + enc(cont), user2Auth);
      assertEquals(0, revokedResume.path("totalCount").asInt(), revokedResume.toString());
      assertEquals(Set.of(), resourceIds(revokedResume));
      assertFalse(revokedResume.has("continuation"), revokedResume.toString());
    } finally {
      setReaderGrantForFolder(parentFolderId, true);
    }
  }

  @Test
  void versionSortedContinuationWalksMixedVersionedAndUnversionedResourcesWithoutNpe() throws Exception {
    String tag = "verwalk" + UUID.randomUUID().toString().replace("-", "");
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var folders = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(owner));
    var homeId = folders.findHomeFolderOf().getResourceId();

    var folderId = createSubfolder(folders, homeId, tag + " Folder");
    indexRichFolder(folderId, tag + " Folder", List.of(), List.of(homeId.getId()), false);
    String v1 = indexRichTemplate("vw-1-" + tag, tag + " V1", "d", null, "1.0.0", "bibo:published",
        "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false, List.of());
    String v2 = indexRichTemplate("vw-2-" + tag, tag + " V2", "d", null, "2.0.0", "bibo:published",
        "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false, List.of());
    String instId = indexAnswer(v1, tag + " Instance", List.of(true), true);
    refresh();

    Set<String> allExpected = Set.of(folderId.getId(), v1, v2, instId);
    for (String sort : List.of("version", "-version", "foldersFirst,-version")) {
      List<String> walked = new ArrayList<>();
      String continuation = "start";
      int pages = 0;
      while (continuation != null && pages++ < 10) {
        JsonNode page = get("/search-deep?q=" + enc(tag) + "&version=all&sort=" + enc(sort)
            + "&limit=1&continuation=" + enc(continuation), user1Auth);
        assertEquals(4, page.path("totalCount").asInt(), sort + " page " + pages + ": " + page);
        walked.addAll(orderedIds(page));
        continuation = page.path("continuation").isTextual() ? page.path("continuation").asText() : null;
      }
      assertEquals(4, walked.size(), sort + " walked=" + walked);
      assertEquals(allExpected, Set.copyOf(walked), sort + " walked=" + walked);
      if ("version".equals(sort)) {
        assertEquals(List.of(v1, v2), walked.subList(0, 2), sort);
      } else if ("-version".equals(sort)) {
        assertEquals(List.of(v2, v1), walked.subList(0, 2), sort);
      } else {
        assertEquals(List.of(folderId.getId(), v2, v1, instId), walked, sort);
      }
    }
  }

  @Test
  void shallowSearchSuppressesNextAndLastLinksBeyondMaxResultWindow() throws Exception {
    String tag = "windowcap" + UUID.randomUUID().toString().replace("-", "");
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    for (int i = 1; i <= 3; i++) {
      indexRichTemplate("wc-" + i + "-" + tag, tag + " Item " + i, "d", null, "1.0.0", "bibo:published",
          "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false, List.of());
    }
    refresh();

    java.lang.reflect.Field windowField =
        org.metadatacenter.config.OpensearchConfig.class.getDeclaredField("maxResultWindow");
    windowField.setAccessible(true);
    int originalWindow = windowField.getInt(cedarConfig.getElasticsearchConfig());
    try {
      windowField.setInt(cedarConfig.getElasticsearchConfig(), 2);

      // Shallow /search with maxResultWindow=2 and totalCount=3:
      // offset=0, limit=1 -> next (offset=1, 1+1<=2) allowed, last (offset=2, 2+1>2) suppressed!
      JsonNode shallow0 = get("/search?q=" + enc(tag) + "&sort=name&limit=1&offset=0", user1Auth);
      assertEquals(3, shallow0.path("totalCount").asInt());
      org.junit.jupiter.api.Assertions.assertTrue(shallow0.path("paging").has("first"), shallow0.path("paging").toString());
      org.junit.jupiter.api.Assertions.assertTrue(shallow0.path("paging").has("next"), shallow0.path("paging").toString());
      assertFalse(shallow0.path("paging").has("last"), "shallow /search must not emit last past maxResultWindow: " + shallow0.path("paging"));

      // offset=1, limit=1 -> next (offset=2, 2+1>2) and last (offset=2) BOTH suppressed!
      JsonNode shallow1 = get("/search?q=" + enc(tag) + "&sort=name&limit=1&offset=1", user1Auth);
      org.junit.jupiter.api.Assertions.assertTrue(shallow1.path("paging").has("first"), shallow1.path("paging").toString());
      org.junit.jupiter.api.Assertions.assertTrue(shallow1.path("paging").has("prev"), shallow1.path("paging").toString());
      assertFalse(shallow1.path("paging").has("next"), "shallow /search must not emit next past maxResultWindow: " + shallow1.path("paging"));
      assertFalse(shallow1.path("paging").has("last"), shallow1.path("paging").toString());

      // /search-deep has no shallow window cap and keeps both next and last cleanly.
      JsonNode deep1 = get("/search-deep?q=" + enc(tag) + "&sort=name&limit=1&offset=1", user1Auth);
      org.junit.jupiter.api.Assertions.assertTrue(deep1.path("paging").has("next"), deep1.path("paging").toString());
      org.junit.jupiter.api.Assertions.assertTrue(deep1.path("paging").has("last"), deep1.path("paging").toString());
      URI deepNext = URI.create(deep1.path("paging").path("next").asText());
      assertEquals(1, get(deepNext.getRawPath() + "?" + deepNext.getRawQuery(), user1Auth).path("resources").size());
    } finally {
      windowField.setInt(cedarConfig.getElasticsearchConfig(), originalWindow);
    }
  }

  @Test
  void pagingLinksForwardEveryV1SearchParameterAcrossFirstNextPrevAndLast() throws Exception {
    String tag = "linkprobe" + UUID.randomUUID().toString().replace("-", "");
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var folders = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(owner));
    var homeId = folders.findHomeFolderOf().getResourceId();
    var folderId = createSubfolder(folders, homeId, tag + " folder");
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(CedarRequestContextFactory.fromUser(owner));
    String cat1 = categories.createCategory(categories.getRootCategory().getResourceId(), "LP1 " + tag, "d", null).getId();
    String cat2 = categories.createCategory(categories.getRootCategory().getResourceId(), "LP2 " + tag, "d", null).getId();

    for (int i = 1; i <= 2; i++) {
      String cedarId = newValueConstraintIri();
      String docId = valueConstraintDocumentId(cedarId);
      FolderServerArtifact vc = ValueConstraintOpenSearchFixtures.newGraphValueConstraint(
          cedarId, tag + " VC " + i, "1." + i + ".0", BiboStatus.PUBLISHED);
      org.junit.jupiter.api.Assertions.assertNotNull(folders.createResourceAsChildOfId(vc, homeId));
      Map<String, Object> info = new LinkedHashMap<>();
      info.put("@id", cedarId);
      info.put("resourceType", CedarResourceType.VALUE_CONSTRAINT.getValue());
      info.put("schema:name", tag + " VC " + i);
      info.put("datatype", "iri");
      info.put("pav:version", "1." + i + ".0");
      info.put("bibo:status", "bibo:published");
      info.put("ownedBy", owner.getId());
      info.put("pav:createdBy", owner.getId());
      info.put("pav:createdOn", "2025-05-10T00:00:00Z");
      info.put("pav:lastUpdatedOn", "2025-05-10T00:00:00Z");
      info.put("isOpen", true);
      Map<String, Object> doc = new LinkedHashMap<>();
      doc.put("cid", cedarId);
      doc.put("summaryText", tag + " VC " + i);
      doc.put("users", List.of(readKey(owner.getId())));
      doc.put("categories", List.of(cat1, cat2));
      doc.put("versionKey", org.metadatacenter.model.ResourceVersion.forValue("1." + i + ".0").sortableKey());
      doc.put("ancestorFolderIds", List.of(homeId.getId(), folderId.getId()));
      doc.put("isOpenEffective", true);
      doc.put("info", info);
      doc.put("possibleValues", Map.of(
          "termSources", List.of("NCIT"),
          "sourceSystems", List.of("bioportal"),
          "ruleKinds", List.of("enumerated"),
          "valueCount", 3,
          "answersExpanded", true));
      openSearch.index(new IndexRequest(INDEX_NAME).id(docId).source(doc), RequestOptions.DEFAULT);
    }
    refresh();

    String query = "q=" + enc(tag)
        + "&q_fields=name"
        + "&min_version=1&max_version=1.9"
        + "&created_after=2025-05-01T00:00:00Z&created_before=2025-06-01T00:00:00Z"
        + "&owned_by=me&created_by=me"
        + "&category_id=" + enc(cat1) + "&category_id=" + enc(cat2) + "&category_match=all"
        + "&term_source=NCIT&source_system=bioportal&rule_kind=enumerated"
        + "&folder_id=" + enc(folderId.getId())
        + "&is_open=true&sort=version&limit=1";

    Map<String, List<String>> expectedDecoded = new LinkedHashMap<>();
    expectedDecoded.put("q_fields", List.of("name"));
    expectedDecoded.put("min_version", List.of("1"));
    expectedDecoded.put("max_version", List.of("1.9"));
    expectedDecoded.put("created_after", List.of("2025-05-01T00:00:00Z"));
    expectedDecoded.put("created_before", List.of("2025-06-01T00:00:00Z"));
    expectedDecoded.put("owned_by", List.of("me"));
    expectedDecoded.put("created_by", List.of("me"));
    expectedDecoded.put("category_id", List.of(cat1, cat2));
    expectedDecoded.put("category_match", List.of("all"));
    expectedDecoded.put("term_source", List.of("NCIT"));
    expectedDecoded.put("source_system", List.of("bioportal"));
    expectedDecoded.put("rule_kind", List.of("enumerated"));
    expectedDecoded.put("is_open", List.of("true"));

    for (String route : List.of("/search?", "/search-deep?")) {
      JsonNode page1 = get(route + query, user1Auth);
      assertEquals(2, page1.path("totalCount").asInt(), page1.toString());
      for (String rel : List.of("first", "next", "last")) {
        String link = page1.path("paging").path(rel).asText("");
        assertFalse(link.isBlank(), route + " missing paging." + rel + ": " + page1.path("paging"));
        Map<String, List<String>> decoded = decodeQueryParams(URI.create(link).getRawQuery());
        for (var entry : expectedDecoded.entrySet()) {
          assertEquals(entry.getValue(), decoded.get(entry.getKey()),
              route + " paging." + rel + " parameter " + entry.getKey() + ": " + link);
        }
        org.junit.jupiter.api.Assertions.assertNotNull(decoded.get("folder_id"), link);
        assertEquals(1, decoded.get("folder_id").size(), link);
      }
      URI nextUri = URI.create(page1.path("paging").path("next").asText());
      JsonNode page2 = get(nextUri.getRawPath() + "?" + nextUri.getRawQuery(), user1Auth);
      assertEquals(2, page2.path("totalCount").asInt());
      assertEquals(1, page2.path("currentOffset").asInt());
      String prev = page2.path("paging").path("prev").asText("");
      assertFalse(prev.isBlank(), route + " missing paging.prev");
      Map<String, List<String>> prevDecoded = decodeQueryParams(URI.create(prev).getRawQuery());
      for (var entry : expectedDecoded.entrySet()) {
        assertEquals(entry.getValue(), prevDecoded.get(entry.getKey()),
            route + " paging.prev parameter " + entry.getKey() + ": " + prev);
      }
    }

    // Repeated ordered boolean_path/boolean_answer pairs survive paging links in exact paired order.
    String tmpl = indexRichTemplate("bp-tmpl-" + tag, tag + " BoolTmpl", "d", null, "1.0.0", "bibo:published",
        "2025-05-01T00:00:00Z", owner.getId(), owner.getId(), List.of(), false, List.of());
    String b1 = indexRichInstance(tmpl, tag + " BoolInst 1", owner.getId(), owner.getId(),
        "2025-05-10T00:00:00Z", List.of(), List.of(homeId.getId()), false, List.of(), true, false);
    String b2 = indexRichInstance(tmpl, tag + " BoolInst 2", owner.getId(), owner.getId(),
        "2025-05-11T00:00:00Z", List.of(), List.of(homeId.getId()), false, List.of(), true, false);
    refresh();
    String boolQuery = "is_based_on=" + enc(tmpl)
        + "&boolean_path=" + enc("/Samples/Frozen") + "&boolean_answer=true"
        + "&boolean_path=" + enc("/Samples/Other") + "&boolean_answer=false"
        + "&sort=name&limit=1";
    for (String route : List.of("/search?", "/search-deep?", "/search-deep?continuation=start&")) {
      JsonNode bp1 = get(route + boolQuery, user1Auth);
      assertEquals(2, bp1.path("totalCount").asInt(), route + ": " + bp1);
      String nextLink = bp1.path("paging").path("next").asText("");
      assertFalse(nextLink.isBlank(), route + " missing next: " + bp1);
      Map<String, List<String>> nextParams = decodeQueryParams(URI.create(nextLink).getRawQuery());
      assertEquals(List.of("/Samples/Frozen", "/Samples/Other"), nextParams.get("boolean_path"), nextLink);
      assertEquals(List.of("true", "false"), nextParams.get("boolean_answer"), nextLink);
      URI nextUri = URI.create(nextLink);
      JsonNode bp2 = get(nextUri.getRawPath() + "?" + nextUri.getRawQuery(), user1Auth);
      assertEquals(Set.of(b1, b2), union(resourceIds(bp1), resourceIds(bp2)));
    }
  }

  private static org.metadatacenter.id.CedarFolderId createSubfolder(
      org.metadatacenter.server.FolderServiceSession folders,
      org.metadatacenter.id.CedarFolderId parentId, String name) throws Exception {
    var folder = new org.metadatacenter.model.folderserver.basic.FolderServerFolder();
    folder.setName(name);
    var id = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(org.metadatacenter.id.CedarFolderId.class);
    org.junit.jupiter.api.Assertions.assertNotNull(folders.createFolderAsChildOfId(folder, parentId, id));
    return id;
  }

  private static String indexRichTemplate(String suffix, String name, String description, String identifier,
                                          String version, String status, String createdOn, String ownedBy,
                                          String createdBy, List<String> categories, boolean isOpen,
                                          List<String> extraReaders) throws Exception {
    return indexRichTemplate(suffix, name, description, identifier, version, status, createdOn, ownedBy, createdBy,
        categories, isOpen, extraReaders, List.of(), isOpen);
  }

  private static String indexRichTemplate(String suffix, String name, String description, String identifier,
                                          String version, String status, String createdOn, String ownedBy,
                                          String createdBy, List<String> categories, boolean isOpen,
                                          List<String> extraReaders, List<String> ancestorFolderIds,
                                          boolean isOpenEffective) throws Exception {
    String documentId = templateId(suffix);
    String cedarId = templateIri(documentId);
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    String effectiveOwner = ownedBy != null ? ownedBy : owner.getId();
    String effectiveCreator = createdBy != null ? createdBy : effectiveOwner;
    var ownerContext = CedarRequestContextFactory.fromUser(owner);
    var folders = CedarDataServices.getInstance().getFolderServiceSession(ownerContext);
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarId);
    template.setName(name);
    template.setDescription(description);
    template.setVersion(version);
    template.setPublicationStatus(status);
    org.junit.jupiter.api.Assertions.assertNotNull(
        folders.createResourceAsChildOfId(template, folders.findHomeFolderOf().getResourceId()));
    List<String> users = new ArrayList<>();
    users.add(readKey(owner.getId()));
    users.addAll(extraReaders);
    setReaderGrant(documentId, extraReaders.contains(readKey(TestAuthUtil.getTestUser2(cedarConfig).getId())));

    Map<String, Object> info = new LinkedHashMap<>();
    info.put("@id", cedarId);
    info.put("resourceType", "template");
    info.put("schema:name", name);
    info.put("schema:description", description);
    if (identifier != null) info.put("schema:identifier", identifier);
    info.put("pav:version", version);
    info.put("bibo:status", status);
    info.put("pav:createdOn", createdOn);
    info.put("pav:lastUpdatedOn", createdOn);
    info.put("ownedBy", effectiveOwner);
    info.put("pav:createdBy", effectiveCreator);
    info.put("isOpen", isOpen);

    Map<String, Object> document = new LinkedHashMap<>();
    document.put("cid", cedarId);
    document.put("summaryText", name + " " + description + (identifier != null ? " " + identifier : ""));
    document.put("users", users);
    if (categories != null && !categories.isEmpty()) document.put("categories", categories);
    document.put("versionKey", org.metadatacenter.model.ResourceVersion.forValue(version).sortableKey());
    if (!ancestorFolderIds.isEmpty()) document.put("ancestorFolderIds", ancestorFolderIds);
    document.put("isOpenEffective", isOpenEffective);
    document.put("info", info);

    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
    SEEDED_DOCUMENT_IDS.add(documentId);
    return cedarId;
  }

  private static String indexRichValueConstraint(String name, String datatype, List<String> termSources,
                                                 List<String> sourceSystems, List<String> ruleKinds,
                                                 int valueCount, boolean answersExpanded) throws Exception {
    String cedarId = newValueConstraintIri();
    String documentId = valueConstraintDocumentId(cedarId);
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var folders = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(owner));
    FolderServerArtifact vc = ValueConstraintOpenSearchFixtures.newGraphValueConstraint(
        cedarId, name, "1.0.0", BiboStatus.PUBLISHED);
    org.junit.jupiter.api.Assertions.assertNotNull(
        folders.createResourceAsChildOfId(vc, folders.findHomeFolderOf().getResourceId()));

    Map<String, Object> info = new LinkedHashMap<>();
    info.put("@id", cedarId);
    info.put("resourceType", CedarResourceType.VALUE_CONSTRAINT.getValue());
    info.put("schema:name", name);
    info.put("datatype", datatype);
    info.put("pav:version", "1.0.0");
    info.put("bibo:status", "bibo:published");
    info.put("ownedBy", owner.getId());

    Map<String, Object> pv = new LinkedHashMap<>();
    pv.put("termSources", termSources);
    pv.put("sourceSystems", sourceSystems);
    pv.put("ruleKinds", ruleKinds);
    pv.put("valueCount", valueCount);
    pv.put("answersExpanded", answersExpanded);

    Map<String, Object> document = new LinkedHashMap<>();
    document.put("cid", cedarId);
    document.put("summaryText", name);
    document.put("users", List.of(readKey(owner.getId())));
    document.put("versionKey", org.metadatacenter.model.ResourceVersion.forValue("1.0.0").sortableKey());
    document.put("info", info);
    document.put("possibleValues", pv);

    openSearch.index(new IndexRequest(INDEX_NAME).id(documentId).source(document), RequestOptions.DEFAULT);
    SEEDED_DOCUMENT_IDS.add(documentId);
    return cedarId;
  }

  private static String indexRichInstance(String templateId, String name, String ownedBy, String createdBy,
                                          String createdOn, List<String> categories, List<String> ancestorFolderIds,
                                          boolean isOpenEffective, List<String> extraReaders,
                                          boolean frozenVal, boolean otherVal) throws Exception {
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var folders = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(owner));
    String id = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE);
    var instance = new FolderServerInstance();
    instance.setId(id);
    instance.setName(name);
    instance.setIsBasedOn(CedarTemplateId.build(templateId));
    org.junit.jupiter.api.Assertions.assertNotNull(
        folders.createResourceAsChildOfId(instance, folders.findHomeFolderOf().getResourceId()));
    List<String> users = new ArrayList<>();
    users.add(readKey(owner.getId()));
    users.addAll(extraReaders);
    if (extraReaders.contains(readKey(TestAuthUtil.getTestUser2(cedarConfig).getId()))) {
      setReaderGrantForArtifact(org.metadatacenter.id.CedarTemplateInstanceId.build(id), true);
    }

    Map<String, Object> info = new LinkedHashMap<>();
    info.put("@id", id);
    info.put("resourceType", "instance");
    info.put("schema:name", name);
    info.put("schema:isBasedOn", templateId);
    info.put("ownedBy", ownedBy);
    info.put("pav:createdBy", createdBy);
    info.put("pav:createdOn", createdOn);
    info.put("pav:lastUpdatedOn", createdOn);

    Map<String, Object> document = new LinkedHashMap<>();
    document.put("cid", id);
    document.put("summaryText", name);
    document.put("users", users);
    if (!categories.isEmpty()) document.put("categories", categories);
    if (!ancestorFolderIds.isEmpty()) document.put("ancestorFolderIds", ancestorFolderIds);
    document.put("isOpenEffective", isOpenEffective);
    document.put("info", info);
    document.put("booleanTemplate", templateId);
    document.put("booleanAnswers", List.of(
        Map.of("path", "/Samples/Frozen", "values", List.of(frozenVal)),
        Map.of("path", "/Samples/Other", "values", List.of(otherVal))));

    openSearch.index(new IndexRequest(INDEX_NAME).id(id).source(document), RequestOptions.DEFAULT);
    return id;
  }

  private static List<String> orderedIds(JsonNode response) {
    return java.util.stream.StreamSupport.stream(response.path("resources").spliterator(), false)
        .map(r -> r.path("@id").asText()).toList();
  }

  private static Set<String> union(Set<String> a, Set<String> b) {
    Set<String> out = new HashSet<>(a);
    out.addAll(b);
    return out;
  }

  private static void setReaderGrantForFolder(org.metadatacenter.id.CedarFolderId folderId, boolean grant) throws Exception {
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var reader = TestAuthUtil.getTestUser2(cedarConfig);
    var request = new ResourcePermissionsRequest();
    request.setOwner(new ResourcePermissionUser(owner.getId()));
    if (grant) {
      request.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
          new ResourcePermissionUser(reader.getId()), ResourceRole.VIEWER));
    }
    var result = CedarDataServices.getInstance()
        .getResourcePermissionServiceSession(CedarRequestContextFactory.fromUser(owner))
        .updateResourcePermissions(folderId, request);
    assertFalse(result.isError(), "folder grant update must succeed");
  }

  private static void indexRichFolder(org.metadatacenter.id.CedarFolderId folderId, String name,
                                      List<String> extraReaders, List<String> ancestorFolderIds,
                                      boolean isOpenEffective) throws Exception {
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    List<String> users = new ArrayList<>();
    users.add(readKey(owner.getId()));
    users.addAll(extraReaders);

    Map<String, Object> info = new LinkedHashMap<>();
    info.put("@id", folderId.getId());
    info.put("resourceType", "folder");
    info.put("schema:name", name);
    info.put("ownedBy", owner.getId());
    info.put("pav:createdBy", owner.getId());
    info.put("pav:createdOn", "2025-05-01T00:00:00Z");
    info.put("pav:lastUpdatedOn", "2025-05-01T00:00:00Z");

    Map<String, Object> document = new LinkedHashMap<>();
    document.put("cid", folderId.getId());
    document.put("summaryText", name);
    document.put("users", users);
    if (!ancestorFolderIds.isEmpty()) document.put("ancestorFolderIds", ancestorFolderIds);
    document.put("isOpenEffective", isOpenEffective);
    document.put("info", info);

    openSearch.index(new IndexRequest(INDEX_NAME).id(folderId.getId()).source(document), RequestOptions.DEFAULT);
  }

  private static String normalizeFolderId(JsonNode response, String folderIri) {
    String uuid = folderIri.substring(folderIri.lastIndexOf('/') + 1);
    return response.toString()
        .replace(enc(folderIri), "<FOLDER>")
        .replace(folderIri, "<FOLDER>")
        .replace(uuid, "<FOLDER_UUID>");
  }

  private static Map<String, List<String>> decodeQueryParams(String rawQuery) {
    Map<String, List<String>> result = new LinkedHashMap<>();
    if (rawQuery == null || rawQuery.isBlank()) {
      return result;
    }
    for (String pair : rawQuery.split("&")) {
      int eq = pair.indexOf('=');
      String key = java.net.URLDecoder.decode(eq >= 0 ? pair.substring(0, eq) : pair, StandardCharsets.UTF_8);
      String val = eq >= 0 ? java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
      result.computeIfAbsent(key, k -> new ArrayList<>()).add(val);
    }
    return result;
  }
}
