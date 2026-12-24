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
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.basic.FolderServerElement;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.PermissionMatrix;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.metadatacenter.util.test.PermissionMatrix.Actor.ANONYMOUS;
import static org.metadatacenter.util.test.PermissionMatrix.Actor.OTHER_USER;
import static org.metadatacenter.util.test.PermissionMatrix.Actor.OWNER;

/**
 * The authorization grids for every artifact type — template, element, field and instance — and for a
 * category, completing the coverage the folder matrix began. These are where metadata actually lives
 * and how it is classified, so a denial that stops working here exposes one user's work to another:
 * the same class of silent failure {@link FoldersAuthorizationMatrixTest} exists to prevent, on the
 * surfaces it did not reach.
 *
 * <p>Every fixture is owned by test user 1 and shared with nobody, so user 2 has no grant on any of
 * them. Each row asserts that an unauthenticated caller is refused and that user 2 is refused. The
 * rows for reads answered from the graph also assert that the owner succeeds. The owner's success is
 * what gives those denials their meaning: it shows the endpoint works and is discriminating by
 * identity rather than being broken for everybody, which a table of 401s and 403s alone cannot
 * distinguish.
 *
 * <p>The four artifact types are driven from one table rather than copied per type. They delegate to
 * the same superclass methods, so their behaviour ought to be identical — but that is a claim about
 * the code, and each type has its own resource class that could gate differently, or not at all. The
 * one asymmetry is real and encoded: instances expose no {@code /versions}, because they are not
 * versioned.
 *
 * <p>Two kinds of artifact route are covered. The graph routes (details, permissions, report and
 * versions) are answered from the workspace graph. Through the content routes a caller reads,
 * downloads, replaces or deletes the document itself, and the resource server proxies each such
 * request to the artifact server. This suite runs no artifact server and points the resource server
 * at a dead port. The resource server checks permission on every content route before it proxies, so
 * a refusal needs no artifact server. If a check went missing, the request would reach the dead port
 * and the caller would receive a 5xx, which fails the row. The owner's success on the content routes
 * needs an artifact server, so those rows assert only the refusals.
 *
 * <p>Categories have no content routes, since every category endpoint is answered from the graph.
 * Their contract differs from artifact access: every authenticated user receives the Viewer role
 * through the Everyone grant on the root category, while category changes require the applicable
 * inherited or direct role. Any Viewer may also read the category ACL. Only a Manager or owner may
 * change it.
 */
@Tag("integration")
public class ArtifactsAndCategoriesAuthorizationMatrixTest {

  static {
    // Must run before the test support boots the server, which reads the Neo4j env vars. Ports are
    // assigned by the OS, so they cannot collide with the dev server or another test in this module.
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0",
        "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1",
        "CEDAR_ARTIFACT_HTTP_PORT", "1",
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1",
        "CEDAR_OPENSEARCH_REST_PORT", "1"));
  }

  public static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  private static Map<PermissionMatrix.Actor, String> actors;
  private static List<Artifact> artifacts;
  private static String categoryPath;
  private static String rootCategoryPath;
  private static String categoryName;
  private static String siblingCategoryName;
  private static String adminAuthHeader;
  private static String user1Id;
  private static String user2Id;
  private static CedarCategoryId categoryId;
  private static CedarCategoryId rootCategoryId;
  private static CedarCategoryId inaccessibleCategoryId;
  private static CedarRequestContext user1Context;
  private static CedarConfig cedarConfig;

  /**
   * One artifact fixture: where its endpoints live, what it is called, and whether it is versioned.
   *
   * @param label     the type, for assertion messages
   * @param path      the encoded path to this artifact, e.g. {@code /template-elements/<encoded id>}
   * @param id        the artifact's identifier
   * @param name      its {@code schema:name}, so a denied write can be shown to have changed nothing
   * @param versioned whether the type exposes {@code /versions}: instances do not, since they are
   *                  not versioned, while templates, elements and fields are
   */
  private record Artifact(String label, String path, String id, String name, boolean versioned) {
  }

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE);
    cedarConfig = CedarConfig.getInstance(environment);

    TestAuthUtil.installInMemoryUserService(cedarConfig);
    actors = Map.of(
        OWNER, TestAuthUtil.getTestUser1AuthHeader(cedarConfig),
        OTHER_USER, TestAuthUtil.getTestUser2AuthHeader(cedarConfig));
    adminAuthHeader = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);

    EmbeddedCedarNeo4j.seed(cedarConfig);

    // No OpenSearch: indexing is a no-op and none of these endpoints search.
    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        ClassScopedSearchPermissionServices.open(cedarConfig));

    user1Context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    user1Id = TestAuthUtil.getTestUser1(cedarConfig).getId();
    user2Id = TestAuthUtil.getTestUser2(cedarConfig).getId();

    // One node per artifact type in the workspace graph, under user 1's home folder. Created through
    // the graph session rather than the REST API on purpose: a POST would proxy the content to the
    // artifact server, which is not running, while every endpoint under test reads only the graph.
    CedarFolderId user1HomeId = CedarDataServices.getInstance().getFolderServiceSession(user1Context).findHomeFolderOf().getResourceId();
    artifacts = List.of(
        createSchemaArtifact(cedarConfig, user1Context, user1HomeId,
            new FolderServerTemplate(), CedarResourceType.TEMPLATE, "/templates", "template"),
        createSchemaArtifact(cedarConfig, user1Context, user1HomeId,
            new FolderServerElement(), CedarResourceType.ELEMENT, "/template-elements", "element"),
        createSchemaArtifact(cedarConfig, user1Context, user1HomeId,
            new FolderServerField(), CedarResourceType.FIELD, "/template-fields", "field"),
        createSchemaArtifact(cedarConfig, user1Context, user1HomeId,
            new org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint(),
            CedarResourceType.VALUE_CONSTRAINT, "/value-constraints", "value constraint"),
        createInstanceArtifact(cedarConfig, user1Context, user1HomeId,
            "/template-instances", "instance"));

    // A category owned by user 1, under the root category that seeding creates.
    FolderServerCategory rootCategory = CedarDataServices.getInstance().getCategoryServiceSession(user1Context).getRootCategory();
    Assertions.assertNotNull(rootCategory, "the seeded graph should contain the root category");
    rootCategoryId = rootCategory.getResourceId();
    categoryName = "Matrix Category";
    FolderServerCategory category = CedarDataServices.getInstance().getCategoryServiceSession(user1Context)
        .createCategory(rootCategoryId, categoryName,
            "Created by ArtifactsAndCategoriesAuthorizationMatrixTest", null);
    Assertions.assertNotNull(category, "the fixture category should have been created");
    categoryId = category.getResourceId();
    categoryPath = "/categories/" + URLEncoder.encode(category.getId(), StandardCharsets.UTF_8);
    rootCategoryPath = "/categories/" + URLEncoder.encode(rootCategoryId.getId(), StandardCharsets.UTF_8);
    siblingCategoryName = "Matrix Category Sibling";
    FolderServerCategory sibling = CedarDataServices.getInstance().getCategoryServiceSession(user1Context)
        .createCategory(rootCategoryId, siblingCategoryName,
            "Sibling created by ArtifactsAndCategoriesAuthorizationMatrixTest", null);
    Assertions.assertNotNull(sibling, "the sibling category fixture should have been created");

    CedarRequestContext user2Context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser2(cedarConfig));
    FolderServerCategory inaccessibleCategory = CedarDataServices.getInstance().getCategoryServiceSession(user2Context)
        .createCategory(rootCategoryId, "Matrix Category Owned By User 2",
            "Used to verify batch attachment preflight", null);
    Assertions.assertNotNull(inaccessibleCategory, "the inaccessible category fixture should have been created");
    inaccessibleCategoryId = inaccessibleCategory.getResourceId();
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
  }

  /**
   * Creates a versioned artifact — template, element or field. The version and publication fields
   * live on {@code FolderServerSchemaArtifact}, so they are set here and not for instances.
   */
  private static Artifact createSchemaArtifact(CedarConfig cedarConfig, CedarRequestContext context,
                                               CedarFolderId parent, FolderServerSchemaArtifact artifact,
                                               CedarResourceType type, String pathPrefix, String label) {
    String name = "Matrix " + label;
    artifact.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(type));
    artifact.setName(name);
    artifact.setDescription("Created by ArtifactsAndCategoriesAuthorizationMatrixTest");
    artifact.setVersion("1.0.0");
    artifact.setPublicationStatus("bibo:draft");
    artifact.setLatestVersion(true);
    artifact.setLatestDraftVersion(true);
    artifact.setLatestPublishedVersion(false);
    return store(context, parent, artifact, pathPrefix, label, name, true);
  }

  /** Creates an instance, which carries neither a version nor a publication status. */
  private static Artifact createInstanceArtifact(CedarConfig cedarConfig, CedarRequestContext context,
                                                 CedarFolderId parent, String pathPrefix, String label) {
    String name = "Matrix " + label;
    FolderServerInstance instance = new FolderServerInstance();
    instance.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE));
    instance.setName(name);
    instance.setDescription("Created by ArtifactsAndCategoriesAuthorizationMatrixTest");
    return store(context, parent, instance, pathPrefix, label, name, false);
  }

  private static Artifact store(CedarRequestContext context, CedarFolderId parent,
                                FolderServerArtifact artifact, String pathPrefix, String label,
                                String name, boolean versioned) {
    FolderServerArtifact created = CedarDataServices.getInstance().getFolderServiceSession(context)
        .createResourceAsChildOfId(artifact, parent);
    Assertions.assertNotNull(created, "the fixture " + label + " should have been created");
    String path = pathPrefix + "/" + URLEncoder.encode(created.getId(), StandardCharsets.UTF_8);
    return new Artifact(label, path, created.getId(), name, versioned);
  }

  /**
   * The same grid over all four artifact types, in one table. The four resources delegate to the same
   * superclass methods, so the expectation is that their authorization behaviour is identical — but
   * "they share a superclass" is a claim about the code, not about the routes, and each type has its
   * own resource class that could gate differently or forget to gate at all. Driving them from one
   * table is what turns that assumption into an assertion, and keeps a new artifact type from being
   * added with no grid of its own.
   *
   * <p>One table rather than four tests on purpose: {@code PermissionMatrix} collects every failing
   * cell, so a single run reports the complete divergence across all types instead of stopping at
   * whichever type happens to run first. The paths carry the type, so attribution is not lost.
   */
  @Test
  public void aSecondUserCannotReachAnotherUsersArtifacts() throws Exception {
    String permissionsBody = "{\"userPermissions\": [], \"groupPermissions\": []}";
    PermissionMatrix matrix = new PermissionMatrix("http://localhost:" + SERVER.getLocalPort(), actors);

    for (Artifact artifact : artifacts) {
      // The node's own metadata: name, description, owner, folder. Leaking it would disclose what a
      // user is working on even without the content.
      matrix.when("GET", artifact.path() + "/details")
          .expect(ANONYMOUS, 401)
          .expect(OWNER, 200)
          .expect(OTHER_USER, 403);

      // The ACL is as sensitive as the artifact: it names who else can see it.
      matrix.when("GET", artifact.path() + "/permissions")
          .expect(ANONYMOUS, 401)
          .expect(OWNER, 200)
          .expect(OTHER_USER, 403);

      matrix.when("GET", artifact.path() + "/report")
          .expect(ANONYMOUS, 401)
          .expect(OWNER, 200)
          .expect(OTHER_USER, 403);

      // Only the schema types are versioned, so only they expose /versions. Asserting it for an
      // instance would pin a 404 that says nothing about authorization.
      if (artifact.versioned()) {
        // The version chain: a stranger must not be able to enumerate a user's drafts.
        matrix.when("GET", artifact.path() + "/versions")
            .expect(ANONYMOUS, 401)
            .expect(OWNER, 200)
            .expect(OTHER_USER, 403);
      }

      // Taking over the ACL is the most valuable single request available here: it would convert a
      // read denial into permanent access. An authenticated stranger is refused with 403
      // (CedarErrorType.PERMISSION), like every other write row.
      matrix.when("PUT", artifact.path() + "/permissions", permissionsBody)
          .header("If-Match", "*")
          .expect(ANONYMOUS, 401)
          .expect(OTHER_USER, 403);

      // The content routes. The document is the metadata itself, and a stranger must not read,
      // download, replace or delete it. The writes send If-Match, since a replacement without one is
      // refused with 428 before its permission check.
      matrix.when("GET", artifact.path())
          .expect(ANONYMOUS, 401)
          .expect(OTHER_USER, 403);

      matrix.when("GET", artifact.path() + "/download")
          .expect(ANONYMOUS, 401)
          .expect(OTHER_USER, 403);

      matrix.when("PUT", artifact.path(), contentBody(artifact))
          .header("If-Match", "*")
          .expect(ANONYMOUS, 401)
          .expect(OTHER_USER, 403);

      matrix.when("DELETE", artifact.path())
          .header("If-Match", "*")
          .expect(ANONYMOUS, 401)
          .expect(OTHER_USER, 403);
    }

    matrix.verify();

    // Statuses alone would not show the refusals had no effect. Re-read each as the owner and confirm
    // it is untouched.
    for (Artifact artifact : artifacts) {
      HttpResponse<String> after = request("GET", artifact.path() + "/details", null, actors.get(OWNER));
      Assertions.assertEquals(200, after.statusCode(),
          "the owner's " + artifact.label() + " should have survived the denied requests");
      JsonNode details = JsonMapper.STRICT_MAPPER.readTree(after.body());
      Assertions.assertEquals(artifact.name(), details.path("schema:name").asText(),
          "a denied request changed the " + artifact.label() + ": " + after.body());
    }
  }

  @Test
  public void aSecondUserCannotReachAnotherUsersCategory() throws Exception {
    String renameBody = "{\"schema:name\": \"Renamed By An Intruder\", \"schema:description\": \"nope\"}";
    String permissionsBody = "{\"userPermissions\": [], \"groupPermissions\": []}";
    String createBody = "{\"schema:name\": \"Created By An Intruder\", \"schema:description\": \"nope\","
        + " \"parentCategoryId\": null}";
    PermissionMatrix matrix = new PermissionMatrix("http://localhost:" + SERVER.getLocalPort(), actors);

    // Everyone receives Viewer on the root category. The role is inherited by every descendant, so
    // any authenticated user can browse both the root and the category created below it.
    matrix.when("GET", categoryPath)
        .expect(ANONYMOUS, 401)
        .expect(OWNER, 200)
        .expect(OTHER_USER, 200);

    matrix.when("GET", rootCategoryPath)
        .expect(ANONYMOUS, 401)
        .expect(OWNER, 200)
        .expect(OTHER_USER, 200);

    // A Viewer may inspect the ACL. Reading it does not authorize changing it.
    matrix.when("GET", categoryPath + "/permissions")
        .expect(ANONYMOUS, 401)
        .expect(OWNER, 200)
        .expect(OTHER_USER, 200);

    // Renaming and deleting someone else's category would corrupt how their artifacts are classified
    // without touching the artifacts themselves, which makes it a quiet kind of damage.
    matrix.when("PUT", categoryPath, renameBody)
        .expect(ANONYMOUS, 401)
        .expect(OTHER_USER, 403);

    matrix.when("DELETE", categoryPath)
        .expect(ANONYMOUS, 401)
        .expect(OTHER_USER, 403);

    // Attaching a child to another user's category is a write to that category.
    matrix.when("POST", "/categories", createBody)
        .expect(ANONYMOUS, 401);

    // Viewer does not include manageGrants. ACL replacement therefore remains forbidden.
    matrix.when("PUT", categoryPath + "/permissions", permissionsBody)
        .header("If-Match", "*")
        .expect(ANONYMOUS, 401)
        .expect(OTHER_USER, 403);

    matrix.verify();

    HttpResponse<String> after = request("GET", categoryPath, null, actors.get(OWNER));
    Assertions.assertEquals(200, after.statusCode(), "the owner's category should have survived the denied requests");
    JsonNode category = JsonMapper.STRICT_MAPPER.readTree(after.body());
    Assertions.assertEquals(categoryName, category.path("schema:name").asText(),
        "a denied request renamed the category: " + after.body());
  }

  @Test
  public void categoryCannotBeRenamedToAnExistingSiblingName() throws Exception {
    String renameBody = "{\"schema:name\": \"" + siblingCategoryName
        + "\", \"schema:description\": \"duplicate sibling name\"}";

    HttpResponse<String> response = request("PUT", categoryPath, renameBody, adminAuthHeader, "\"1\"");
    Assertions.assertEquals(409, response.statusCode(), response.body());
    Assertions.assertTrue(response.body().contains("categoryAlreadyPresent"), response.body());

    HttpResponse<String> after = request("GET", categoryPath, null, adminAuthHeader);
    Assertions.assertEquals(200, after.statusCode(), after.body());
    Assertions.assertEquals(categoryName, JsonMapper.STRICT_MAPPER.readTree(after.body()).path("schema:name").asText());
  }

  @Test
  public void duplicateCategoryCreationReturnsConflictInsteadOfFalseCreationEtag() throws Exception {
    String duplicateBody = "{\"schema:name\":\"" + categoryName
        + "\",\"schema:description\":\"duplicate\",\"parentCategoryId\":\""
        + rootCategoryId.getId() + "\",\"schema:identifier\":\"duplicate\"}";

    HttpResponse<String> response = request("POST", "/categories", duplicateBody, adminAuthHeader);

    Assertions.assertEquals(409, response.statusCode(), response.body());
    Assertions.assertTrue(response.headers().firstValue("ETag").isEmpty(),
        "a conflict must not advertise a newly-created category revision");
  }

  @Test
  public void categoryDeleteRefusesChildrenAndAttachedArtifacts() throws Exception {
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(user1Context);
    FolderServerCategory guardedParent = categories.createCategory(rootCategoryId, "REST Delete Guard Parent",
        "Parent with a child", null);
    FolderServerCategory guardedChild = categories.createCategory(guardedParent.getResourceId(),
        "REST Delete Guard Child", "Blocks deletion of its parent", null);
    String guardedParentPath = "/categories/" + URLEncoder.encode(guardedParent.getId(), StandardCharsets.UTF_8);

    HttpResponse<String> guardedParentGet = request("GET", guardedParentPath, null, adminAuthHeader);
    Assertions.assertEquals(200, guardedParentGet.statusCode(), guardedParentGet.body());
    HttpResponse<String> childBlocked = request("DELETE", guardedParentPath, null, adminAuthHeader,
        guardedParentGet.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(409, childBlocked.statusCode(), childBlocked.body());
    Assertions.assertTrue(childBlocked.body().contains("categoryCanNotBeDeleted"), childBlocked.body());
    Assertions.assertTrue(childBlocked.body().contains("nonEmptyCategory"), childBlocked.body());
    Assertions.assertTrue(childBlocked.body().contains("\"childCategoryCount\":1"), childBlocked.body());
    Assertions.assertNotNull(categories.getCategoryById(guardedChild.getResourceId()));

    FolderServerCategory guardedAttached = categories.createCategory(rootCategoryId, "REST Delete Guard Attached",
        "Category with an attached artifact", null);
    Artifact artifact = artifacts.get(0);
    Assertions.assertTrue(categories.attachCategoryToArtifact(
        guardedAttached.getResourceId(), CedarUntypedArtifactId.build(artifact.id())));
    String guardedAttachedPath = "/categories/"
        + URLEncoder.encode(guardedAttached.getId(), StandardCharsets.UTF_8);
    HttpResponse<String> guardedAttachedGet = request("GET", guardedAttachedPath, null, adminAuthHeader);
    Assertions.assertEquals(200, guardedAttachedGet.statusCode(), guardedAttachedGet.body());
    HttpResponse<String> artifactBlocked = request("DELETE", guardedAttachedPath, null, adminAuthHeader,
        guardedAttachedGet.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(409, artifactBlocked.statusCode(), artifactBlocked.body());
    Assertions.assertTrue(artifactBlocked.body().contains("\"artifactCount\":1"), artifactBlocked.body());
    Assertions.assertNotNull(categories.getCategoryById(guardedAttached.getResourceId()));
  }

  @Test
  public void concurrentCategoryDeletesConvergeWithoutServerErrors() throws Exception {
    FolderServerCategory category = CedarDataServices.getInstance().getCategoryServiceSession(user1Context)
        .createCategory(rootCategoryId, "Concurrent Delete Category " + UUID.randomUUID(),
            "A sacrificial category for the repeated DELETE regression test", null);
    Assertions.assertNotNull(category);
    String path = "/categories/" + URLEncoder.encode(category.getId(), StandardCharsets.UTF_8);
    HttpResponse<String> current = request("GET", path, null, adminAuthHeader);
    Assertions.assertEquals(200, current.statusCode(), current.body());
    String etag = current.headers().firstValue("ETag").orElseThrow();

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
          return request("DELETE", path, null, adminAuthHeader, etag).statusCode();
        }));
      }
      Assertions.assertTrue(ready.await(5, TimeUnit.SECONDS));
      start.countDown();
      List<Integer> statuses = new ArrayList<>(count);
      for (Future<Integer> future : futures) {
        statuses.add(future.get());
      }
      Assertions.assertEquals(1, statuses.stream().filter(status -> status == 204).count(), statuses::toString);
      Assertions.assertTrue(statuses.stream().allMatch(status -> status == 204 || status == 404 || status == 412),
          () -> "concurrent DELETE returned a non-convergent status: " + statuses);

      String staleBody = "{\"schema:name\":\"Deleted Category\","
          + "\"schema:description\":\"must stay deleted\",\"schema:identifier\":\"deleted\"}";
      for (String ifMatch : List.of("\"1\"", "*")) {
        HttpResponse<String> staleUpdate = request("PUT", path, staleBody, adminAuthHeader, ifMatch);
        Assertions.assertEquals(412, staleUpdate.statusCode(), staleUpdate.body());
      }
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  public void categoryPermissionReplacementUsesETags() throws Exception {
    String path = categoryPath + "/permissions";
    String body = "{\"owner\":{\"@id\":\"" + user1Id
        + "\"},\"userPermissions\":[],\"groupPermissions\":[]}";

    HttpResponse<String> initial = request("GET", path, null, adminAuthHeader);
    Assertions.assertEquals(200, initial.statusCode(), initial.body());
    Assertions.assertEquals("\"1\"", initial.headers().firstValue("ETag").orElse(null));

    HttpResponse<String> missing = request("PUT", path, body, adminAuthHeader);
    Assertions.assertEquals(428, missing.statusCode(), missing.body());

    HttpResponse<String> updated = request("PUT", path, body, adminAuthHeader, "\"1\"");
    Assertions.assertEquals(200, updated.statusCode(), updated.body());
    Assertions.assertEquals("\"2\"", updated.headers().firstValue("ETag").orElse(null));

    HttpResponse<String> stale = request("PUT", path, body, adminAuthHeader, "\"1\"");
    Assertions.assertEquals(412, stale.statusCode(), stale.body());

    HttpResponse<String> wildcard = request("PUT", path, body, adminAuthHeader, "*");
    Assertions.assertEquals(200, wildcard.statusCode(), wildcard.body());
    Assertions.assertEquals("\"3\"", wildcard.headers().firstValue("ETag").orElse(null));
  }

  @Test
  public void categoryAclRequiresRoleVocabulary() throws Exception {
    FolderServerCategory category = CedarDataServices.getInstance().getCategoryServiceSession(user1Context)
        .createCategory(rootCategoryId, "REST Category Roles " + UUID.randomUUID(),
            "Category used to verify the role-based ACL contract", null);
    Assertions.assertNotNull(category);
    String categoryRoute = "/categories/" + URLEncoder.encode(category.getId(), StandardCharsets.UTF_8);
    String aclRoute = categoryRoute + "/permissions";

    HttpResponse<String> initial = request("GET", aclRoute, null, adminAuthHeader);
    Assertions.assertEquals(200, initial.statusCode(), initial.body());
    String legacyBody = "{\"userPermissions\":[{\"user\":{\"@id\":\"" + user2Id
        + "\"},\"permission\":\"attach\"}],\"groupPermissions\":[]}";
    HttpResponse<String> legacyUpdate = request("PUT", aclRoute, legacyBody, adminAuthHeader,
        initial.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(400, legacyUpdate.statusCode(), legacyUpdate.body());

    String legacyValueBody = "{\"userPermissions\":[{\"user\":{\"@id\":\"" + user2Id
        + "\"},\"role\":\"attach\"}],\"groupPermissions\":[]}";
    HttpResponse<String> legacyValueUpdate = request("PUT", aclRoute, legacyValueBody,
        adminAuthHeader, initial.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(400, legacyValueUpdate.statusCode(), legacyValueUpdate.body());

    String roleBody = "{\"userPermissions\":[{\"user\":{\"@id\":\"" + user2Id
        + "\"},\"role\":\"editor\"}],\"groupPermissions\":[]}";
    HttpResponse<String> roleUpdate = request("PUT", aclRoute, roleBody, adminAuthHeader,
        initial.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(200, roleUpdate.statusCode(), roleUpdate.body());

    HttpResponse<String> categoryAsUser2 = request("GET", categoryRoute, null, actors.get(OTHER_USER));
    Assertions.assertEquals(200, categoryAsUser2.statusCode(), categoryAsUser2.body());
    JsonNode currentUser = JsonMapper.STRICT_MAPPER.readTree(categoryAsUser2.body()).path("currentUserPermissions");
    Assertions.assertEquals("editor", currentUser.path("role").asText());
    Assertions.assertTrue(containsText(currentUser.path("capabilities"), "updateCategory"));
    Assertions.assertFalse(containsText(currentUser.path("capabilities"), "manageGrants"));
  }

  @Test
  public void categoryOwnershipTransferIsSeparateFromAclReplacement() throws Exception {
    FolderServerCategory category = CedarDataServices.getInstance().getCategoryServiceSession(user1Context)
        .createCategory(rootCategoryId, "REST Category Transfer " + UUID.randomUUID(),
            "Category used to verify ownership transfer", null);
    Assertions.assertNotNull(category);
    String categoryRoute = "/categories/" + URLEncoder.encode(category.getId(), StandardCharsets.UTF_8);
    String aclRoute = categoryRoute + "/permissions";

    HttpResponse<String> initial = request("GET", aclRoute, null, actors.get(OWNER));
    String grantBody = "{\"userPermissions\":[{\"user\":{\"@id\":\"" + user2Id
        + "\"},\"role\":\"manager\"}],\"groupPermissions\":[]}";
    HttpResponse<String> granted = request("PUT", aclRoute, grantBody, actors.get(OWNER),
        initial.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(200, granted.statusCode(), granted.body());

    String transferBody = "{\"newOwnerId\":\"" + user2Id + "\"}";
    HttpResponse<String> adminAttempt = request("PATCH", aclRoute,
        transferBody, adminAuthHeader, granted.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(403, adminAttempt.statusCode(), adminAttempt.body());

    HttpResponse<String> transferred = request("PATCH", aclRoute,
        transferBody, actors.get(OWNER), granted.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(200, transferred.statusCode(), transferred.body());
    JsonNode response = JsonMapper.STRICT_MAPPER.readTree(transferred.body());
    Assertions.assertEquals(user2Id, response.path("owner").path("@id").asText());
    Assertions.assertEquals(0, response.path("userPermissions").size(),
        "The new owner's direct Manager grant must be removed during transfer");
  }

  @Test
  public void batchCategoryAttachValidatesEveryCategoryBeforeMutating() throws Exception {
    Artifact artifact = artifacts.get(0);
    String body = "{\"artifactId\":\"" + artifact.id() + "\",\"categoryIds\":[\""
        + categoryId.getId() + "\",\"" + inaccessibleCategoryId.getId() + "\"]}";

    HttpResponse<String> response = request("POST", "/command/attach-categories", body, actors.get(OWNER));
    Assertions.assertEquals(403, response.statusCode(), response.body());

    List<CedarCategoryId> attached = CedarDataServices.getInstance().getCategoryServiceSession(user1Context)
        .getAttachedCategoryIds(CedarUntypedArtifactId.build(artifact.id()));
    Assertions.assertTrue(attached.stream().noneMatch(categoryId::equals),
        "the permitted category must not be attached when a later category fails preflight");
  }

  @Test
  public void valueConstraintClassificationChecksBothSidesBeforeChangingAnyLinks() throws Exception {
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(user1Context);
    Artifact constraint = artifacts.stream().filter(a -> a.id().contains("/value-constraints/")).findFirst().orElseThrow();
    var aid = CedarUntypedArtifactId.build(constraint.id());
    var first = categories.createCategory(rootCategoryId, "Constraint first", "Classification test", null);
    var second = categories.createCategory(rootCategoryId, "Constraint second", "Classification test", null);
    var body = JsonMapper.STRICT_MAPPER.createObjectNode().put("artifactId", constraint.id());
    var ids = body.putArray("categoryIds").add(first.getId()).add(second.getId());
    String permitted = body.toString();
    ids.add(inaccessibleCategoryId.getId());
    String mixed = body.toString();
    String attach = "/command/attach-categories";
    String detach = "/command/detach-categories";
    Assertions.assertEquals(403, request("POST", attach, mixed, actors.get(OWNER)).statusCode());
    Assertions.assertFalse(categories.getAttachedCategoryIds(aid).contains(first.getResourceId()));
    var attached = request("POST", attach, permitted, actors.get(OWNER));
    Assertions.assertEquals(200, attached.statusCode(), attached.body());
    Assertions.assertEquals(2, categories.getAttachedCategoryIds(aid).stream()
        .filter(c -> c.equals(first.getResourceId()) || c.equals(second.getResourceId())).count());
    var duplicate = request("POST", attach, permitted, actors.get(OWNER));
    Assertions.assertEquals(409, duplicate.statusCode(), duplicate.body());
    Assertions.assertEquals(403, request("POST", detach, mixed, actors.get(OWNER)).statusCode());
    Assertions.assertTrue(categories.getAttachedCategoryIds(aid).contains(second.getResourceId()));
    Assertions.assertEquals(200, request("POST", detach, permitted, actors.get(OWNER)).statusCode());
    Assertions.assertFalse(categories.getAttachedCategoryIds(aid).contains(second.getResourceId()));
    Assertions.assertFalse(categories.getAttachedCategoryIds(aid).contains(first.getResourceId()));
  }

  /**
   * One category attached and detached through the list commands.
   * Attaching is a graph MERGE, so attaching a second time leaves one attachment rather than failing.
   * The category is this test's own and ends detached, because the batch test above expects the
   * shared category to stay off the shared artifact.
   */
  @Test
  public void anOwnerAttachesAndDetachesOneCategory() throws Exception {
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(user1Context);
    FolderServerCategory single = categories.createCategory(rootCategoryId, "Single Attach Category",
        "Attached and detached by anOwnerAttachesAndDetachesOneCategory", null);
    Artifact artifact = artifacts.get(1);
    CedarUntypedArtifactId artifactId = CedarUntypedArtifactId.build(artifact.id());
    String attachBody = "{\"artifactId\":\"" + artifact.id() + "\",\"categoryIds\":[\"" + single.getId() + "\"]}";

    HttpResponse<String> attached = request("POST", "/command/attach-categories", attachBody, actors.get(OWNER));
    Assertions.assertEquals(200, attached.statusCode(), attached.body());
    Assertions.assertEquals(artifact.id(), JsonMapper.STRICT_MAPPER.readTree(attached.body()).get("@id").asText(),
        "the response should describe the artifact the category was attached to");
    Assertions.assertTrue(categories.getAttachedCategoryIds(artifactId).contains(single.getResourceId()));

    HttpResponse<String> again = request("POST", "/command/attach-categories", attachBody, actors.get(OWNER));
    Assertions.assertEquals(409, again.statusCode(), again.body());
    Assertions.assertEquals("categoryHierarchyConflict",
        JsonMapper.STRICT_MAPPER.readTree(again.body()).get("errorKey").asText());
    Assertions.assertEquals(1, categories.getAttachedCategoryIds(artifactId).stream()
        .filter(single.getResourceId()::equals).count(), "a second attach must not duplicate the attachment");

    HttpResponse<String> detached = request("POST", "/command/detach-categories", attachBody, actors.get(OWNER));
    Assertions.assertEquals(200, detached.statusCode(), detached.body());
    Assertions.assertFalse(categories.getAttachedCategoryIds(artifactId).contains(single.getResourceId()));

    // Detaching a category that is no longer attached is the caller's mistake, so it is not found.
    HttpResponse<String> notAttached = request("POST", "/command/detach-categories", attachBody, actors.get(OWNER));
    Assertions.assertEquals(404, notAttached.statusCode(), notAttached.body());
    Assertions.assertEquals("unableToDetachCategory",
        JsonMapper.STRICT_MAPPER.readTree(notAttached.body()).get("errorKey").asText());
  }

  /**
   * Attaching needs the updateResource capability on the artifact and attachCategory on each category,
   * and detaching the same with detachCategory. Each refusal must leave the graph as it was.
   */
  @Test
  public void theCategoryCommandsRefuseCallersWithoutBothCapabilities() throws Exception {
    var categories = CedarDataServices.getInstance().getCategoryServiceSession(user1Context);
    Artifact artifact = artifacts.get(2);
    CedarUntypedArtifactId artifactId = CedarUntypedArtifactId.build(artifact.id());
    String attachOwn = "{\"artifactId\":\"" + artifact.id() + "\",\"categoryIds\":[\"" + categoryId.getId() + "\"]}";
    String attachOthers = "{\"artifactId\":\"" + artifact.id() + "\",\"categoryIds\":[\""
        + inaccessibleCategoryId.getId() + "\"]}";
    List<List<String>> cases = List.of(
        List.of("/command/attach-categories", attachOwn, attachOthers, attachOwn.replace("}", ",\"categoryId\":\"x\"}")),
        List.of("/command/detach-categories", attachOwn, attachOthers, attachOwn.replace("}", ",\"categoryId\":\"x\"}")));
    for (List<String> each : cases) {
      String command = each.get(0);
      HttpResponse<String> anonymous = request("POST", command, each.get(1), null);
      Assertions.assertEquals(401, anonymous.statusCode(), command + ": " + anonymous.body());

      // User 2 has no grant on user 1's artifact.
      HttpResponse<String> stranger = request("POST", command, each.get(1), actors.get(OTHER_USER));
      Assertions.assertEquals(403, stranger.statusCode(), command + ": " + stranger.body());

      // The owner of the artifact, but not of the category, which belongs to user 2.
      HttpResponse<String> notTheCategoryOwner = request("POST", command, each.get(2), actors.get(OWNER));
      Assertions.assertEquals(403, notTheCategoryOwner.statusCode(), command + ": " + notTheCategoryOwner.body());

      // The body may carry only the keys the command defines.
      HttpResponse<String> extraKey = request("POST", command, each.get(3), actors.get(OWNER));
      Assertions.assertEquals(400, extraKey.statusCode(), command + ": " + extraKey.body());
    }

    List<CedarCategoryId> attached = categories.getAttachedCategoryIds(artifactId);
    Assertions.assertFalse(attached.contains(categoryId), "a refused attach must not attach");
    Assertions.assertFalse(attached.contains(inaccessibleCategoryId), "a refused attach must not attach");
  }

  /**
   * The removed routes: the single-category attach command, which the list command replaces, and the
   * POST on each download path, which the GET replaces. The command path no longer exists, so it is
   * not found; each download path still answers GET, so a POST to it is not allowed.
   */
  @Test
  public void theRemovedRoutesAreNotServed() throws Exception {
    Artifact artifact = artifacts.get(0);
    String body = "{\"artifactId\":\"" + artifact.id() + "\",\"categoryId\":\"" + categoryId.getId() + "\"}";
    HttpResponse<String> attach = request("POST", "/command/attach-category", body, actors.get(OWNER));
    Assertions.assertEquals(404, attach.statusCode(), attach.body());

    for (Artifact each : artifacts) {
      HttpResponse<String> download = request("POST", each.path() + "/download", null, actors.get(OWNER));
      Assertions.assertEquals(405, download.statusCode(), each.label() + ": " + download.body());
    }
  }

  /**
   * The folder contents extract: the folder listing with only the fields a caller names, meant for
   * folders holding many artifacts. Each entry carries its identifier and type, the named graph
   * properties and nothing else, and naming {@code categories} adds the attached categories, which
   * are not a property of the node and are looked up per artifact.
   *
   * <p>The test lists a folder of its own. The home folder is shared with every class in the JVM,
   * which fill it past the first page.
   */
  @Test
  public void theContentsExtractCarriesOnlyTheNamedFields() throws Exception {
    var folders = CedarDataServices.getInstance().getFolderServiceSession(user1Context);
    org.metadatacenter.model.folderserver.basic.FolderServerFolder folder =
        new org.metadatacenter.model.folderserver.basic.FolderServerFolder();
    folder.setName("Extract Folder");
    folder.setDescription("Listed by theContentsExtractCarriesOnlyTheNamedFields");
    CedarFolderId folderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    Assertions.assertNotNull(folders.createFolderAsChildOfId(folder, folders.findHomeFolderOf().getResourceId(), folderId));
    List<Artifact> listedArtifacts = List.of(
        createSchemaArtifact(cedarConfig, user1Context, folderId,
            new FolderServerTemplate(), CedarResourceType.TEMPLATE, "/templates", "template"),
        createSchemaArtifact(cedarConfig, user1Context, folderId,
            new FolderServerElement(), CedarResourceType.ELEMENT, "/template-elements", "element"),
        createSchemaArtifact(cedarConfig, user1Context, folderId,
            new FolderServerField(), CedarResourceType.FIELD, "/template-fields", "field"),
        createSchemaArtifact(cedarConfig, user1Context, folderId,
            new org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint(),
            CedarResourceType.VALUE_CONSTRAINT, "/value-constraints", "value constraint"),
        createInstanceArtifact(cedarConfig, user1Context, folderId, "/template-instances", "instance"));

    var categories = CedarDataServices.getInstance().getCategoryServiceSession(user1Context);
    FolderServerCategory listed = categories.createCategory(rootCategoryId, "Extract Category",
        "Attached for theContentsExtractCarriesOnlyTheNamedFields", null);
    Artifact tagged = listedArtifacts.get(listedArtifacts.size() - 1);
    CedarUntypedArtifactId taggedId = CedarUntypedArtifactId.build(tagged.id());
    Assertions.assertTrue(categories.attachCategoryToArtifact(listed.getResourceId(), taggedId));
    String extractPath = "/folders/" + URLEncoder.encode(folderId.getId(), StandardCharsets.UTF_8)
        + "/contents-extract?field_names=" + URLEncoder.encode("schema:name,categories", StandardCharsets.UTF_8);

    try {
      HttpResponse<String> response = request("GET", extractPath, null, actors.get(OWNER));
      Assertions.assertEquals(200, response.statusCode(), response.body());
      Map<String, JsonNode> byId = new java.util.HashMap<>();
      JsonMapper.STRICT_MAPPER.readTree(response.body()).get("resources")
          .forEach(entry -> byId.put(entry.get("@id").asText(), entry));
      Assertions.assertEquals(listedArtifacts.size(), byId.size(), "the unfiltered folder holds all five artifact kinds");
      for (Artifact artifact : listedArtifacts) {
        JsonNode entry = byId.get(artifact.id());
        Assertions.assertNotNull(entry, "the extract should list the " + artifact.label() + ": " + response.body());
        List<String> keys = new ArrayList<>();
        entry.fieldNames().forEachRemaining(keys::add);
        Assertions.assertEquals(java.util.Set.of("@id", "resourceType", "schema:name", "categories"),
            java.util.Set.copyOf(keys), artifact.label() + " should carry only the named fields");
        Assertions.assertEquals(artifact.name(), entry.get("schema:name").asText());
      }
      Assertions.assertTrue(containsText(byId.get(tagged.id()).get("categories"), listed.getId()),
          "the attached category should be listed: " + byId.get(tagged.id()));

      List<Artifact> sorted = listedArtifacts.stream()
          .sorted(java.util.Comparator.comparing(Artifact::name)).toList();
      String basePath = extractPath.substring(0, extractPath.indexOf('?'));
      // Existing clients ask for exactly the four original types. Their pages must be unchanged.
      String legacy = basePath + "?resource_types=template,element,field,instance&version=all&publication_status=all";
      var originalKinds = request("GET", legacy, null, actors.get(OWNER));
      Assertions.assertEquals(200, originalKinds.statusCode(), originalKinds.body());
      JsonNode originalPage = JsonMapper.STRICT_MAPPER.readTree(originalKinds.body());
      Assertions.assertEquals(4, originalPage.path("totalCount").asInt());
      for (JsonNode entry : originalPage.path("resources")) {
        Assertions.assertNotEquals("value-constraint", entry.path("resourceType").asText());
      }
      for (boolean selectedFields : List.of(true, false)) {
        String pageUrl = "http://localhost:" + SERVER.getLocalPort() + basePath
            + "?resource_types=template,element,field,instance,value-constraint&version=all&publication_status=all&sort=name&limit=1"
            + (selectedFields ? "&field_names=schema%3Aname%2Ccategories" : "");
        int offset = 0;
        while (pageUrl != null) {
          JsonNode page = readExtractPage(pageUrl, sorted, offset, selectedFields, tagged.id(), listed.getId());
          var links = page.path("paging").fields();
          while (links.hasNext()) {
            var link = links.next();
            if (link.getValue().isNull()) continue;
            URI uri = URI.create(link.getValue().asText());
            Map<String, String> query = new java.util.HashMap<>();
            for (String parameter : uri.getRawQuery().split("&")) {
              String[] pair = parameter.split("=", 2);
              query.put(java.net.URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                  java.net.URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
            }
            Assertions.assertEquals(selectedFields ? "schema:name,categories" : null, query.get("field_names"),
                link.getKey() + " must preserve the projection");
            Assertions.assertEquals("name", query.get("sort"));
            Assertions.assertEquals("all", query.get("version"));
            Assertions.assertEquals("all", query.get("publication_status"));
            Assertions.assertEquals(java.util.Set.of("template", "element", "field", "instance", "value-constraint"),
                java.util.Set.of(query.get("resource_types").split(",")));
            readExtractPage(uri.toString(), sorted, Integer.parseInt(query.getOrDefault("offset", "0")),
                selectedFields, tagged.id(), listed.getId());
          }
          pageUrl = page.path("paging").path("next").isTextual() ? page.path("paging").path("next").asText() : null;
          offset++;
        }
        Assertions.assertEquals(sorted.size(), offset, "follow every generated next link");
      }

      Assertions.assertEquals(401, request("GET", extractPath, null, null).statusCode());
      Assertions.assertEquals(403, request("GET", extractPath, null, actors.get(OTHER_USER)).statusCode());
      String missing = "/folders/" + URLEncoder.encode(
          "https://repo.metadatacenter.orgx/folders/" + UUID.randomUUID(), StandardCharsets.UTF_8) + "/contents-extract";
      Assertions.assertEquals(404, request("GET", missing, null, actors.get(OWNER)).statusCode());
    } finally {
      categories.detachCategoryFromArtifact(listed.getResourceId(), taggedId);
    }
  }

  private JsonNode readExtractPage(String url, List<Artifact> artifacts, int offset, boolean selectedFields,
                                   String taggedId, String categoryId) throws Exception {
    HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(URI.create(url))
        .header("Authorization", actors.get(OWNER)).GET().build(), HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode page = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals(artifacts.size(), page.path("totalCount").asInt());
    Assertions.assertEquals(offset, page.path("currentOffset").asInt());
    Assertions.assertEquals(1, page.path("resources").size());
    JsonNode entry = page.path("resources").get(0);
    Artifact expected = artifacts.get(offset);
    Assertions.assertEquals(expected.id(), entry.path("@id").asText());
    java.util.Set<String> keys = new java.util.HashSet<>();
    entry.fieldNames().forEachRemaining(keys::add);
    Assertions.assertEquals(selectedFields ? java.util.Set.of("@id", "resourceType", "schema:name", "categories")
        : java.util.Set.of("@id", "resourceType"), keys);
    if (selectedFields) {
      Assertions.assertEquals(expected.name(), entry.path("schema:name").asText());
      Assertions.assertEquals(expected.id().equals(taggedId) ? 1 : 0, entry.path("categories").size());
      if (expected.id().equals(taggedId)) Assertions.assertTrue(containsText(entry.path("categories"), categoryId));
    }
    return page;
  }

  private HttpResponse<String> request(String method, String path, String body, String authHeader) throws Exception {
    return request(method, path, body, authHeader, null);
  }

  /** A replacement document for a denied content write. The check precedes validation, so it need not be valid. */
  private static String contentBody(Artifact artifact) {
    return JsonMapper.STRICT_MAPPER.createObjectNode()
        .put("@id", artifact.id())
        .put("schema:name", "Overwritten By An Intruder")
        .toString();
  }

  private static boolean containsText(JsonNode array, String expected) {
    for (JsonNode value : array) {
      if (expected.equals(value.asText())) {
        return true;
      }
    }
    return false;
  }

  private HttpResponse<String> request(String method, String path, String body, String authHeader,
                                       String ifMatch) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Content-Type", "application/json");
    if (authHeader != null) {
      builder.header("Authorization", authHeader);
    }
    if (ifMatch != null) {
      builder.header("If-Match", ifMatch);
    }
    builder.method(method, body == null
        ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body));
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

}
