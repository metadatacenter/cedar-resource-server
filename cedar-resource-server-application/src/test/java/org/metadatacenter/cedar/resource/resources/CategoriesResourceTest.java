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
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Categories classify artifacts in a tree under one root, which every signed-in user may read. The tree can be read
 * whole, a page of categories at a time, or one category at a time. A new category is created under a parent the
 * user may add to, with a name unique among its siblings.
 */
@Tag("integration")
public class CategoriesResourceTest {

  static {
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

  private static String authHeaderAdmin;
  private static String user2Id;
  private static String authHeaderUser1;
  private static String authHeaderUser2;
  private static String rootCategoryId;
  private static CedarRequestContext user1Context;
  private static CedarRequestContext user2Context;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    CedarConfig cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    authHeaderAdmin = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
    user2Id = TestAuthUtil.getTestUser2(cedarConfig).getId();
    authHeaderUser1 = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    authHeaderUser2 = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);
    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        ClassScopedSearchPermissionServices.open(cedarConfig));
    user1Context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    user2Context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser2(cedarConfig));
    rootCategoryId = CedarDataServices.getInstance().getCategoryServiceSession(user1Context).getRootCategory().getId();
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
  }

  @Test
  public void nonStringCategoryFieldsAreRejectedWithoutChangingStoredState() throws Exception {
    String parent = ownCategory("String contract parent " + UUID.randomUUID());
    String id = create("String contract child " + UUID.randomUUID(), parent);
    String path = "/categories/" + encode(id);
    HttpResponse<String> before = get(path, authHeaderUser1);
    String etag = before.headers().firstValue("ETag").orElseThrow();
    JsonNode stored = read(before, 200);
    long count = read(get("/categories?limit=1", authHeaderUser1), 200).path("totalCount").asLong();
    for (String property : List.of("schema:name", "schema:description")) {
      for (String invalid : List.of("{}", "[]", "123", "true")) {
        var body = JsonMapper.STRICT_MAPPER.createObjectNode();
        body.put("schema:name", "Rejected " + UUID.randomUUID());
        body.put("schema:description", "");
        body.set(property, JsonMapper.STRICT_MAPPER.readTree(invalid));
        read(write("PUT", path, body.toString(), authHeaderUser1, etag), 400);
        body.put("parentCategoryId", parent);
        read(post(body.toString()), 400);
        HttpResponse<String> after = get(path, authHeaderUser1);
        Assertions.assertEquals(etag, after.headers().firstValue("ETag").orElseThrow());
        Assertions.assertEquals(stored, read(after, 200));
        Assertions.assertEquals(count, read(get("/categories?limit=1", authHeaderUser1), 200).path("totalCount").asLong());
      }
    }
    var emptyDescription = JsonMapper.STRICT_MAPPER.createObjectNode();
    emptyDescription.put("schema:name", stored.path("schema:name").asText());
    emptyDescription.put("schema:description", "");
    read(write("PUT", path, emptyDescription.toString(), authHeaderUser1, etag), 200);
  }

  @Test
  public void theTreeIsReadWholeOrAPageAtATime() throws Exception {
    String stem = "Category " + UUID.randomUUID();
    String parent = ownCategory(stem);
    String childA = create(stem + " A", parent);
    String childB = create(stem + " B", parent);

    JsonNode tree = read(get("/categories/tree", authHeaderUser2), 200);
    Assertions.assertEquals(rootCategoryId, tree.path("@id").asText(), tree.toString());
    JsonNode created = child(tree, parent);
    Assertions.assertNotNull(created, "the new category is in the tree: " + tree);
    List<String> grandchildren = new ArrayList<>();
    created.path("children").forEach(c -> grandchildren.add(c.path("@id").asText()));
    Assertions.assertEquals(List.of(childA, childB).stream().sorted().toList(), grandchildren.stream().sorted().toList());

    JsonNode first = read(get("/categories?limit=2&offset=0", authHeaderUser1), 200);
    long total = first.path("totalCount").asLong();
    Assertions.assertTrue(total >= 4, "the root and the three new categories: " + first);
    Assertions.assertEquals(2, first.path("categories").size());
    Assertions.assertEquals(2, first.path("request").path("limit").asInt());
    Assertions.assertTrue(first.path("paging").has("next"), first.path("paging").toString());
    JsonNode last = read(get("/categories?limit=2&offset=" + (total - 1), authHeaderUser1), 200);
    Assertions.assertEquals(1, last.path("categories").size(), "the last page holds what is left");
    read(get("/categories?limit=0", authHeaderUser1), 400);

    JsonNode root = read(get("/categories/root", authHeaderUser1), 200);
    Assertions.assertEquals(rootCategoryId, root.path("@id").asText());
    JsonNode one = read(get("/categories/" + encode(childA), authHeaderUser2), 200);
    Assertions.assertEquals(stem + " A", one.path("schema:name").asText(), one.toString());
  }

  @Test
  public void aCategoryPageDefaultsTo100AndAllowsAtMost500() throws Exception {
    JsonNode unlimited = read(get("/categories", authHeaderUser1), 200);
    Assertions.assertEquals(100, unlimited.path("request").path("limit").asInt());

    JsonNode widest = read(get("/categories?limit=500", authHeaderUser1), 200);
    Assertions.assertEquals(500, widest.path("request").path("limit").asInt());

    read(get("/categories?limit=501", authHeaderUser1), 400);
  }

  @Test
  public void aPageNumberParameterIsRefusedNamingIt() throws Exception {
    for (String name : List.of("page", "pageSize", "page_size")) {
      JsonNode error = read(get("/categories?" + name + "=2", authHeaderUser1), 400);
      Assertions.assertEquals("2", error.path("parameters").path(name).asText(null), name + " -> " + error);
    }
  }

  @Test
  public void aCategoryIsCreatedOnlyUnderAParentThatExistsWithANameItsSiblingsDoNotUse() throws Exception {
    String stem = "Category " + UUID.randomUUID();
    String parent = ownCategory(stem);
    create(stem + " child", parent);

    JsonNode conflict = read(post(body(stem + " child", parent)), 409);
    Assertions.assertEquals("uniqueConstraintCollision", conflict.path("errorKey").asText(), conflict.toString());
    Assertions.assertEquals(stem + " child", conflict.path("parameters").path("name").asText(), conflict.toString());
    JsonNode underRoot = read(post(body(stem + " at the root", rootCategoryId)), 403);
    Assertions.assertEquals("noWriteAccessToCategory", underRoot.path("errorKey").asText(), underRoot.toString());
    JsonNode missingParent = read(post(body(stem + " orphan",
        rootCategoryId.substring(0, rootCategoryId.lastIndexOf('/') + 1) + UUID.randomUUID())), 400);
    Assertions.assertEquals("parentCategoryNotFound", missingParent.path("errorKey").asText(), missingParent.toString());
    read(post("{\"schema:name\": \"x\"}"), 400);
  }

  @Test
  public void everyCategoryReadRequiresASignedInUser() throws Exception {
    for (String path : List.of("/categories", "/categories/tree", "/categories/root")) {
      Assertions.assertEquals(401, get(path, null).statusCode(), path);
    }
  }

  @Test
  public void categoryAliasesShareReadsRevisionsAndAuthorization() throws Exception {
    String id = ownCategory("Addressing " + UUID.randomUUID());
    String uuid = id.substring(id.lastIndexOf('/') + 1);
    for (String suffix : List.of("", "/permissions")) {
      HttpResponse<String> full = get("/categories/" + encode(id) + suffix, authHeaderUser1);
      read(full, 200);
      for (String alias : List.of(uuid, "categories/" + uuid)) {
        String path = "/categories/" + encode(alias) + suffix;
        HttpResponse<String> shortRead = get(path, authHeaderUser1);
        Assertions.assertEquals(read(full, 200), read(shortRead, 200), path);
        Assertions.assertEquals(full.headers().firstValue("ETag"), shortRead.headers().firstValue("ETag"), path);
        Assertions.assertEquals(401, get(path, null).statusCode(), path);
        read(get(path, authHeaderUser2), 200); // Categories remain shared vocabulary.
      }
    }
    String rootUuid = rootCategoryId.substring(rootCategoryId.lastIndexOf('/') + 1);
    Assertions.assertEquals(read(get("/categories/" + encode(rootCategoryId), authHeaderUser1), 200),
        read(get("/categories/" + rootUuid, authHeaderUser1), 200));
    Assertions.assertEquals(rootCategoryId, read(get("/categories/root", authHeaderUser1), 200).path("@id").asText());
    Assertions.assertEquals(rootCategoryId, read(get("/categories/tree", authHeaderUser1), 200).path("@id").asText());
    HttpResponse<String> deletion = write("DELETE", "/categories/" + rootUuid, null, authHeaderAdmin, "*");
    Assertions.assertEquals("noWriteAccessToCategory", read(deletion, 403).path("errorKey").asText());
    HttpResponse<String> fullDeletion = write("DELETE", "/categories/" + encode(rootCategoryId), null, authHeaderAdmin, "*");
    Assertions.assertEquals(deletion.statusCode(), fullDeletion.statusCode());
    Assertions.assertEquals(read(deletion, 403).path("errorKey"), read(fullDeletion, 403).path("errorKey"));
  }

  @Test
  public void categoryAliasesShareConditionalRecordWritesAndDeletion() throws Exception {
    String id = ownCategory("Addressed record " + UUID.randomUUID());
    String full = "/categories/" + encode(id);
    String shortPath = "/categories/" + id.substring(id.lastIndexOf('/') + 1);
    String etag = get(full, authHeaderUser1).headers().firstValue("ETag").orElseThrow();
    String update = JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of(
        "schema:name", "Addressed rename " + UUID.randomUUID(), "schema:description", "changed"));
    read(write("PUT", shortPath, update, authHeaderUser1, null), 428);
    read(write("PUT", shortPath, update, authHeaderUser2, etag), 403);
    HttpResponse<String> updated = write("PUT", shortPath, update, authHeaderUser1, etag);
    Assertions.assertEquals(id, read(updated, 200).path("@id").asText());
    Assertions.assertEquals(updated.headers().firstValue("ETag"), get(full, authHeaderUser1).headers().firstValue("ETag"));
    read(write("PUT", full, update, authHeaderUser1, etag), 412);
    read(write("DELETE", shortPath, null, authHeaderUser2, "*"), 403);
    read(write("DELETE", shortPath, null, authHeaderUser1, null), 428);
    read(write("DELETE", shortPath, null, authHeaderUser1, etag), 412);
    Assertions.assertEquals(204, write("DELETE", shortPath, null, authHeaderUser1,
        updated.headers().firstValue("ETag").orElseThrow()).statusCode());
    read(get(full, authHeaderUser1), 404);
    read(write("PUT", full, update, authHeaderUser1, etag), 412);
  }

  @Test
  public void categoryAliasesShareAclRevisionsAndOwnership() throws Exception {
    String id = ownCategory("Addressed permissions " + UUID.randomUUID());
    String full = "/categories/" + encode(id) + "/permissions";
    String shortPath = "/categories/" + id.substring(id.lastIndexOf('/') + 1) + "/permissions";
    String typed = "/categories/" + encode("categories/" + id.substring(id.lastIndexOf('/') + 1)) + "/permissions";
    String etag = get(full, authHeaderUser1).headers().firstValue("ETag").orElseThrow();
    String grants = "{\"userPermissions\":[],\"groupPermissions\":[]}";
    read(write("PUT", shortPath, grants, authHeaderUser1, null), 428);
    read(write("PUT", shortPath, grants, authHeaderUser2, etag), 403);
    HttpResponse<String> replaced = write("PUT", shortPath, grants, authHeaderUser1, etag);
    read(replaced, 200);
    read(write("PUT", full, grants, authHeaderUser1, etag), 412);
    Assertions.assertEquals(read(replaced, 200), read(get(full, authHeaderUser1), 200));
    String transfer = JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("newOwnerId", user2Id));
    read(write("PATCH", typed, transfer, authHeaderUser1, null), 428);
    read(write("PATCH", shortPath, transfer, authHeaderUser2, "*"), 403);
    read(write("PATCH", typed, transfer, authHeaderUser1, etag), 412);
    HttpResponse<String> transferred = write("PATCH", typed, transfer, authHeaderUser1,
        replaced.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(user2Id, read(transferred, 200).path("owner").path("@id").asText());
    Assertions.assertEquals(read(transferred, 200), read(get(full, authHeaderUser2), 200));
    Assertions.assertEquals(transferred.headers().firstValue("ETag"), get(full, authHeaderUser2).headers().firstValue("ETag"));
    read(write("PUT", shortPath, grants, authHeaderUser1, "*"), 403);
  }

  @Test
  public void categoryPathsRejectWrongKindsAndDoNotRetargetFullIris() throws Exception {
    String uuid = UUID.randomUUID().toString();
    String wrong = "/categories/" + encode("groups/" + uuid);
    for (String suffix : List.of("", "/permissions")) {
      read(get(wrong + suffix, authHeaderUser1), 400);
      read(write("PUT", wrong + suffix, "{}", authHeaderUser1, "*"), 400);
    }
    read(write("DELETE", wrong, null, authHeaderUser1, "*"), 400);
    read(write("PATCH", wrong + "/permissions", "{}", authHeaderUser1, "*"), 400);
    read(get("/categories/" + uuid, authHeaderUser1), 404);
    String id = ownCategory("Opaque category " + UUID.randomUUID());
    read(get("/categories/" + encode(id.replace("/categories/", "/groups/")), authHeaderUser1), 404);
  }

  /**
   * Classifier for Everyone opens one category, and what is beneath it, to every user. Tagging still
   * needs edit access to the artifact, so an open category lets a user tag their own work and nobody
   * else's. The root cannot be opened, because that would open every category at once.
   */
  @Test
  public void anOpenCategoryLetsAnyUserTagTheArtifactsTheyMayEdit() throws Exception {
    String open = ownCategory("Open category " + UUID.randomUUID());
    String beneath = create("Beneath the open category", open);
    String closed = ownCategory("Closed category " + UUID.randomUUID());
    String theirs = template(user1Context);
    String own = template(user2Context);
    Assertions.assertEquals(List.of("readCategory"), capabilities(open));
    read(attach(own, open), 403);

    CedarConfig config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    String everyone = CedarDataServices.getInstance().getGroupServiceSession(user1Context)
        .findGroupByName(config.getFolderStructureConfig().getEverybodyGroup().getName()).getId();
    String grant = JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("userPermissions", List.of(),
        "groupPermissions", List.of(Map.of("group", Map.of("@id", everyone), "role", "classifier"))));
    read(write("PUT", "/categories/" + encode(rootCategoryId) + "/permissions", grant, authHeaderAdmin, "*"), 400);
    read(write("PUT", "/categories/" + encode(open) + "/permissions", grant, authHeaderUser1, "*"), 200);

    for (String category : List.of(open, beneath)) {
      Assertions.assertEquals(List.of("attachCategory", "detachCategory", "readCategory"), capabilities(category));
      read(attach(own, category), 200);
      read(attach(theirs, category), 403);
    }
    Assertions.assertEquals(List.of("readCategory"), capabilities(closed));
    read(attach(own, closed), 403);
  }

  @Test
  public void groupingAndRetiredCategoriesRejectNewAttachmentsWhileKeepingExistingAndDetach() throws Exception {
    String stem = "Attachable " + UUID.randomUUID();
    String groupingBody = JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of(
        "schema:name", stem + " Group",
        "schema:description", "Groups children only",
        "parentCategoryId", rootCategoryId,
        "attachable", false));
    JsonNode grouping = read(write("POST", "/categories", groupingBody, authHeaderAdmin, null), 201);
    String groupId = grouping.get("@id").asText();
    Assertions.assertFalse(grouping.get("attachable").asBoolean());
    Assertions.assertFalse(capabilitiesFor(groupId, authHeaderAdmin).contains("attachCategory"));

    String leaf = read(write("POST", "/categories", body(stem + " Leaf", groupId), authHeaderAdmin, null), 201).get("@id").asText();
    JsonNode leafDetails = read(get("/categories/" + encode(leaf), authHeaderAdmin), 200);
    Assertions.assertTrue(leafDetails.get("attachable").asBoolean());

    String doc = template(user1Context);
    // Grouping category cannot be attached even by admin.
    HttpResponse<String> groupAttach = write("POST", "/command/attach-categories",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("artifactId", doc, "categoryIds", List.of(groupId))),
        authHeaderAdmin, null);
    Assertions.assertEquals(400, groupAttach.statusCode(), groupAttach.body());
    Assertions.assertEquals("categoryNotAttachable",
        JsonMapper.STRICT_MAPPER.readTree(groupAttach.body()).get("errorKey").asText());

    // Attach leaf, then retire it (attachable=false) while in use: allowed, existing remains, new attach rejected, detach still works.
    read(write("POST", "/command/attach-categories",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("artifactId", doc, "categoryIds", List.of(leaf))),
        authHeaderAdmin, null), 200);
    String leafEtag = get("/categories/" + encode(leaf), authHeaderAdmin).headers().firstValue("ETag").orElseThrow();
    HttpResponse<String> retired = CLIENT.send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/categories/" + encode(leaf)))
        .header("Authorization", authHeaderAdmin)
        .header("Content-Type", "application/merge-patch+json")
        .header("If-Match", leafEtag)
        .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"attachable\":false}")).build(),
        HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(200, retired.statusCode(), retired.body());
    Assertions.assertFalse(JsonMapper.STRICT_MAPPER.readTree(retired.body()).get("attachable").asBoolean());
    Assertions.assertTrue(capabilitiesFor(leaf, authHeaderAdmin).contains("detachCategory"));
    Assertions.assertFalse(capabilitiesFor(leaf, authHeaderAdmin).contains("attachCategory"));

    String otherDoc = template(user1Context);
    HttpResponse<String> afterRetire = write("POST", "/command/attach-categories",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("artifactId", otherDoc, "categoryIds", List.of(leaf))),
        authHeaderAdmin, null);
    Assertions.assertEquals(400, afterRetire.statusCode(), afterRetire.body());

    // Detaching the retired category from the first artifact still succeeds.
    read(write("POST", "/command/detach-categories",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("artifactId", doc, "categoryIds", List.of(leaf))),
        authHeaderAdmin, null), 200);
  }

  @Test
  public void attachingAChildReplacesItsAttachedParentAndRefusesParentOrDuplicate() throws Exception {
    String stem = "Hierarchy " + UUID.randomUUID();
    String parent = ownCategory(stem + " Parent");
    String child = create(stem + " Child", parent);
    String doc = template(user1Context);

    // Batch containing both parent and child is rejected (400).
    HttpResponse<String> both = write("POST", "/command/attach-categories",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("artifactId", doc, "categoryIds", List.of(parent, child))),
        authHeaderUser1, null);
    Assertions.assertEquals(400, both.statusCode(), both.body());
    Assertions.assertEquals("categoryHierarchyConflict",
        JsonMapper.STRICT_MAPPER.readTree(both.body()).get("errorKey").asText());

    // Attach parent, then attach child -> auto-replaces parent with child.
    read(write("POST", "/command/attach-categories",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("artifactId", doc, "categoryIds", List.of(parent))),
        authHeaderUser1, null), 200);
    read(write("POST", "/command/attach-categories",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("artifactId", doc, "categoryIds", List.of(child))),
        authHeaderUser1, null), 200);

    var attached = CedarDataServices.getInstance().getCategoryServiceSession(user1Context)
        .getAttachedCategoryIds(org.metadatacenter.id.CedarUntypedArtifactId.build(doc))
        .stream().map(org.metadatacenter.id.CedarCategoryId::getId).toList();
    Assertions.assertEquals(List.of(child), attached, "attaching a child must replace its attached parent");

    // Re-attaching the child (duplicate) is rejected (409).
    HttpResponse<String> dup = write("POST", "/command/attach-categories",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("artifactId", doc, "categoryIds", List.of(child))),
        authHeaderUser1, null);
    Assertions.assertEquals(409, dup.statusCode(), dup.body());

    // Trying to attach the parent while the child is attached is rejected (409).
    HttpResponse<String> anc = write("POST", "/command/attach-categories",
        JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("artifactId", doc, "categoryIds", List.of(parent))),
        authHeaderUser1, null);
    Assertions.assertEquals(409, anc.statusCode(), anc.body());
    Assertions.assertEquals("categoryHierarchyConflict",
        JsonMapper.STRICT_MAPPER.readTree(anc.body()).get("errorKey").asText());
  }

  private static List<String> capabilitiesFor(String id, String auth) throws Exception {
    JsonNode node = find(read(get("/categories/tree", auth), 200), id);
    Assertions.assertNotNull(node, id + " is in the tree");
    List<String> capabilities = new ArrayList<>();
    node.path("currentUserPermissions").path("capabilities").forEach(c -> capabilities.add(c.asText()));
    return capabilities.stream().sorted().toList();
  }

  /** What the second user may do with a category, as the tree states it. */
  private static List<String> capabilities(String id) throws Exception {
    JsonNode node = find(read(get("/categories/tree", authHeaderUser2), 200), id);
    Assertions.assertNotNull(node, id + " is in the tree");
    List<String> capabilities = new ArrayList<>();
    node.path("currentUserPermissions").path("capabilities").forEach(c -> capabilities.add(c.asText()));
    return capabilities.stream().sorted().toList();
  }

  private static JsonNode find(JsonNode node, String id) {
    if (node.path("@id").asText().equals(id)) {
      return node;
    }
    for (JsonNode c : node.path("children")) {
      JsonNode found = find(c, id);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static HttpResponse<String> attach(String artifactId, String categoryId) throws Exception {
    return write("POST", "/command/attach-categories", JsonMapper.STRICT_MAPPER.writeValueAsString(
        Map.of("artifactId", artifactId, "categoryIds", List.of(categoryId))), authHeaderUser2, null);
  }

  /** A template in its owner's home folder, recorded in the graph, which is all that tagging reads. */
  private static String template(CedarRequestContext owner) {
    CedarConfig config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    var folders = CedarDataServices.getInstance().getFolderServiceSession(owner);
    var template = new FolderServerTemplate();
    template.setId(config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName("Tagged template " + UUID.randomUUID());
    template.setDescription("Created by the category test");
    template.setVersion("0.0.1");
    template.setPublicationStatus("bibo:draft");
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    template.setLatestPublishedVersion(false);
    return folders.createResourceAsChildOfId(template, folders.findHomeFolderOf().getResourceId()).getId();
  }

  private static HttpResponse<String> write(String method, String path, String body, String auth, String etag)
      throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Authorization", auth).header("Content-Type", "application/json");
    if (etag != null) builder.header("If-Match", etag);
    return CLIENT.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
  }

  /** A category directly under the root, owned by the first user, as an administrator would create it. */
  private static String ownCategory(String name) throws Exception {
    return CedarDataServices.getInstance().getCategoryServiceSession(user1Context)
        .createCategory(org.metadatacenter.id.CedarCategoryId.build(rootCategoryId), name, "Created by the category test",
            null).getId();
  }

  private static JsonNode child(JsonNode node, String id) {
    for (JsonNode c : node.path("children")) {
      if (c.path("@id").asText().equals(id)) {
        return c;
      }
    }
    return null;
  }

  private static String create(String name, String parentId) throws Exception {
    return read(post(body(name, parentId)), 201).get("@id").asText();
  }

  private static String body(String name, String parentId) throws Exception {
    return JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("schema:name", name,
        "schema:description", "Created by the category test", "parentCategoryId", parentId));
  }

  private static HttpResponse<String> post(String body) throws Exception {
    return CLIENT.send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/categories"))
        .header("Content-Type", "application/json")
        .header("Authorization", authHeaderUser1)
        .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> get(String path, String authHeader) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path));
    if (authHeader != null) {
      builder.header("Authorization", authHeader);
    }
    return CLIENT.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static JsonNode read(HttpResponse<String> response, int status) throws Exception {
    Assertions.assertEquals(status, response.statusCode(), response.body());
    return JsonMapper.STRICT_MAPPER.readTree(response.body());
  }

  private static String encode(String id) {
    return URLEncoder.encode(id, StandardCharsets.UTF_8);
  }
}
