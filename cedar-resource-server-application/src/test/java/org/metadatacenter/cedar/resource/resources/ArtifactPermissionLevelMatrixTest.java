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
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerElement;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.SearchPermissionQueueEventType;
import org.metadatacenter.server.search.permission.SearchPermissionOutboxReader;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.PermissionMatrix;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.URLEncoder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.metadatacenter.util.test.PermissionMatrix.Actor.ANONYMOUS;
import static org.metadatacenter.util.test.PermissionMatrix.Actor.OTHER_USER;
import static org.metadatacenter.util.test.PermissionMatrix.Actor.OWNER;

/** REST matrix for the capabilities each role supplies across every artifact type. */
@Tag("integration")
public class ArtifactPermissionLevelMatrixTest {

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
  private static CedarConfig cedarConfig;
  private static SearchPermissionOutboxReader outbox;
  private static CedarRequestContext user1Context;
  private static CedarRequestContext user2Context;
  private static CedarUser user1;
  private static CedarUser user2;
  private static CedarFolderId user1HomeId;

  /** One artifact fixture: its REST path, and whether its type exposes {@code /versions}. */
  private record Fixture(String label, String path, FolderServerArtifact node, boolean versioned) {
  }

  /** The four artifact types: how to build one, where its endpoints live, and whether it is versioned. */
  private record Type(String label, String pathPrefix, CedarResourceType resourceType,
                      Supplier<FolderServerArtifact> factory, boolean versioned) {
  }

  private static final List<Type> TYPES = List.of(
      new Type("template", "/templates", CedarResourceType.TEMPLATE, FolderServerTemplate::new, true),
      new Type("element", "/template-elements", CedarResourceType.ELEMENT, FolderServerElement::new, true),
      new Type("field", "/template-fields", CedarResourceType.FIELD, FolderServerField::new, true),
      // Instances are not versioned, so they expose no /versions route.
      new Type("instance", "/template-instances", CedarResourceType.INSTANCE, FolderServerInstance::new, false));

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE);
    cedarConfig = CedarConfig.getInstance(environment);

    TestAuthUtil.installInMemoryUserService(cedarConfig);
    actors = Map.of(
        OWNER, TestAuthUtil.getTestUser1AuthHeader(cedarConfig),
        OTHER_USER, TestAuthUtil.getTestUser2AuthHeader(cedarConfig));

    EmbeddedCedarNeo4j.seed(cedarConfig);

    outbox = new SearchPermissionOutboxReader(cedarConfig);
    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        outbox.enqueueService());

    user1 = TestAuthUtil.getTestUser1(cedarConfig);
    user2 = TestAuthUtil.getTestUser2(cedarConfig);
    user1Context = CedarRequestContextFactory.fromUser(user1);
    user2Context = CedarRequestContextFactory.fromUser(user2);
    user1HomeId = CedarDataServices.getInstance().getFolderServiceSession(user1Context).findHomeFolderOf().getResourceId();
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
    if (outbox != null) {
      outbox.close();
    }
  }

  /**
   * Viewer permits artifact reads but not content writes or grant management. The artifact server is
   * on a dead port, so a content write that passed its permission check would answer 5xx rather than
   * the 403 the row expects.
   */
  @Test
  public void aViewerGrantProvidesViewerCapabilitiesOnly() throws Exception {
    List<Fixture> readable = fixtures("viewer-readable", ResourceRole.VIEWER);
    List<Fixture> resharable = fixtures("viewer-resharable", ResourceRole.VIEWER);

    PermissionMatrix matrix = new PermissionMatrix("http://localhost:" + SERVER.getLocalPort(), actors);

    for (Fixture f : readable) {
      matrix.when("GET", f.path() + "/details")
          .expect(ANONYMOUS, 401).expect(OWNER, 200).expect(OTHER_USER, 200);
      matrix.when("GET", f.path() + "/permissions")
          .expect(ANONYMOUS, 401).expect(OWNER, 200).expect(OTHER_USER, 200);
      matrix.when("GET", f.path() + "/report")
          .expect(ANONYMOUS, 401).expect(OWNER, 200).expect(OTHER_USER, 200);
      if (f.versioned()) {
        matrix.when("GET", f.path() + "/versions")
            .expect(ANONYMOUS, 401).expect(OWNER, 200).expect(OTHER_USER, 200);
      }
      // Reading the content does not authorize replacing or deleting it.
      matrix.when("PUT", f.path(), contentBody(f))
          .header("If-Match", "*")
          .expect(ANONYMOUS, 401).expect(OTHER_USER, 403);
      matrix.when("DELETE", f.path())
          .header("If-Match", "*")
          .expect(ANONYMOUS, 401).expect(OTHER_USER, 403);
    }

    // Refused, so these fixtures are not mutated and need no isolation beyond their own set. An
    // authenticated re-sharer is refused with 403 (permission denial via CedarErrorType.PERMISSION);
    // an anonymous caller is refused with 401 by the authentication layer.
    for (Fixture f : resharable) {
      matrix.when("PUT", f.path() + "/permissions", resharePermissionsBody())
          .header("If-Match", "*")
          .expect(ANONYMOUS, 401).expect(OTHER_USER, 403);
    }

    matrix.verify();

    // A refusal must have changed nothing. The refused writes left each node in place and unrenamed,
    // and user 2's Viewer grant survives the denied re-share.
    for (Fixture f : readable) {
      Assertions.assertEquals(f.node().getName(), details(f, actors.get(OWNER)).path("schema:name").asText(),
          "the refused content writes should have left the " + f.label() + " in place");
    }
    for (Fixture f : resharable) {
      Assertions.assertTrue(user2Permissions().userHasCapability(f.node().getResourceId(), ResourceCapability.READ_RESOURCE),
          "the refused ACL update should have left the " + f.label() + "'s permissions untouched");
      Assertions.assertEquals(List.of(), outbox.eventsFor(f.node().getId()),
          "the refused ACL update must not tell the search index the " + f.label() + "'s permissions changed");
    }
  }

  /** Editor permits editing but not grant management on every artifact type. */
  @Test
  public void anEditorGrantDoesNotConferGrantManagement() throws Exception {
    List<Fixture> fixtures = fixtures("editor", ResourceRole.EDITOR);
    PermissionMatrix matrix = new PermissionMatrix("http://localhost:" + SERVER.getLocalPort(), actors);
    for (Fixture f : fixtures) {
      matrix.when("GET", f.path() + "/details")
          .expect(ANONYMOUS, 401).expect(OWNER, 200).expect(OTHER_USER, 200);
      matrix.when("PUT", f.path() + "/permissions", resharePermissionsBody())
          .header("If-Match", "*")
          .expect(ANONYMOUS, 401).expect(OTHER_USER, 403);
    }
    matrix.verify();
    for (Fixture f : fixtures) {
      Assertions.assertTrue(user2Permissions().userHasCapability(
          f.node().getResourceId(), ResourceCapability.UPDATE_RESOURCE));
      Assertions.assertFalse(user2Permissions().userHasCapability(
          f.node().getResourceId(), ResourceCapability.MANAGE_GRANTS));
    }
  }

  /** Manager permits grant management on every artifact type. */
  @Test
  public void aManagerGrantConfersGrantManagementOnEveryType() throws Exception {
    List<Fixture> readable = fixtures("manager-readable", ResourceRole.MANAGER);
    List<Fixture> resharable = fixtures("manager-resharable", ResourceRole.MANAGER);

    PermissionMatrix matrix = new PermissionMatrix("http://localhost:" + SERVER.getLocalPort(), actors);

    for (Fixture f : readable) {
      matrix.when("GET", f.path() + "/details")
          .expect(ANONYMOUS, 401).expect(OWNER, 200).expect(OTHER_USER, 200);
    }

    // Each re-share row gets its own fixture, because this one succeeds and rewrites the ACL.
    for (Fixture f : resharable) {
      matrix.when("PUT", f.path() + "/permissions", resharePermissionsBody())
          .header("If-Match", "*")
          .expect(ANONYMOUS, 401).expect(OTHER_USER, 200);
    }

    matrix.verify();

    // The submitted ACL omits user 2, so a successful replacement removes their own Manager grant.
    for (Fixture f : resharable) {
      Assertions.assertFalse(user2Permissions().userHasCapability(f.node().getResourceId(), ResourceCapability.UPDATE_RESOURCE),
          "the successful Manager ACL replacement should remove the omitted " + f.label() + " grant");
      // Without this event the worker never rewrites the index's permission fields, and user 2 keeps
      // finding an artifact they can no longer open.
      Assertions.assertEquals(List.of(SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED),
          outbox.eventsFor(f.node().getId()),
          "the ACL replacement should record exactly one resource-permission event for the " + f.label());
    }
  }

  /**
   * Making an artifact public needs the OpenView capability, which only a Manager holds. A Viewer and
   * an Editor are refused both ways and leave the artifact as it was. The Manager row shows that the
   * same request is otherwise acceptable, so the refusals are the capability check's.
   */
  @Test
  public void onlyAManagerMayChangeAnArtifactsOpenView() throws Exception {
    for (ResourceRole role : List.of(ResourceRole.VIEWER, ResourceRole.EDITOR, ResourceRole.MANAGER)) {
      int expected = role == ResourceRole.MANAGER ? 200 : 403;
      List<Fixture> closed = fixtures("openview-closed-" + role, role);
      List<Fixture> opened = fixtures("openview-opened-" + role, role);
      for (Fixture f : opened) {
        changeOpenView(f, true, actors.get(OWNER));
      }

      PermissionMatrix matrix = new PermissionMatrix("http://localhost:" + SERVER.getLocalPort(), actors);
      for (Fixture f : closed) {
        matrix.when("PATCH", f.path(), openBody(true))
            .header("Content-Type", "application/merge-patch+json")
            .header("If-Match", "*")
            .expect(ANONYMOUS, 401).expect(OTHER_USER, expected);
      }
      for (Fixture f : opened) {
        matrix.when("PATCH", f.path(), openBody(false))
            .header("Content-Type", "application/merge-patch+json")
            .header("If-Match", "*")
            .expect(ANONYMOUS, 401).expect(OTHER_USER, expected);
      }
      matrix.verify();

      boolean changed = role == ResourceRole.MANAGER;
      for (Fixture f : closed) {
        Assertions.assertEquals(changed, details(f, actors.get(OWNER)).path("isOpen").asBoolean(),
            "a " + role + " making the " + f.label() + " open should " + (changed ? "" : "not ") + "have opened it");
      }
      for (Fixture f : opened) {
        Assertions.assertEquals(!changed, details(f, actors.get(OWNER)).path("isOpen").asBoolean(),
            "a " + role + " making the " + f.label() + " not open should " + (changed ? "" : "not ") + "have closed it");
      }
    }
  }

  @Test
  public void artifactDetailsExposeTheEffectiveAuthorityReport() throws Exception {
    for (Fixture fixture : fixtures("details-authority", ResourceRole.EDITOR)) {
      JsonNode ownerDetails = details(fixture, actors.get(OWNER));
      JsonNode ownerPermissions = ownerDetails.path("currentUserPermissions");
      Assertions.assertTrue(ownerPermissions.path("owner").asBoolean(), fixture.label());
      Assertions.assertTrue(ownerPermissions.path("role").isNull(), fixture.label());
      Assertions.assertTrue(ownerPermissions.path("capabilities").toString().contains("transferOwnership"),
          fixture.label());

      JsonNode editorDetails = details(fixture, actors.get(OTHER_USER));
      JsonNode editorPermissions = editorDetails.path("currentUserPermissions");
      Assertions.assertFalse(editorPermissions.path("owner").asBoolean(), fixture.label());
      Assertions.assertEquals("editor", editorPermissions.path("role").asText(), fixture.label());
      Assertions.assertTrue(editorPermissions.path("capabilities").toString().contains("updateResource"),
          fixture.label());
      Assertions.assertFalse(editorPermissions.path("capabilities").toString().contains("manageGrants"),
          fixture.label());
    }
  }

  // ── fixtures and helpers ───────────────────────────────────────────────────

  /** One artifact of every type, under user 1's home folder, each granting the given role to user 2. */
  private static List<Fixture> fixtures(String tag, ResourceRole role) {
    List<Fixture> built = new ArrayList<>();
    for (Type type : TYPES) {
      FolderServerArtifact artifact = type.factory().get();
      artifact.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(type.resourceType()));
      artifact.setName("PLM " + tag + " " + type.label());
      artifact.setDescription("Created by ArtifactPermissionLevelMatrixTest");
      // Version and publication fields live on the schema types only; instances carry neither.
      if (artifact instanceof FolderServerSchemaArtifact schema) {
        schema.setVersion("1.0.0");
        schema.setPublicationStatus("bibo:draft");
        schema.setLatestVersion(true);
        schema.setLatestDraftVersion(true);
        schema.setLatestPublishedVersion(false);
      }
      FolderServerArtifact created = CedarDataServices.getInstance().getFolderServiceSession(user1Context)
          .createResourceAsChildOfId(artifact, user1HomeId);
      Assertions.assertNotNull(created, "the fixture " + type.label() + " should have been created");

      grantToUser2(created, role);
      built.add(new Fixture(type.label(),
          type.pathPrefix() + "/" + URLEncoder.encode(created.getId(), StandardCharsets.UTF_8),
          created, type.versioned()));
    }
    return built;
  }

  private static void grantToUser2(FolderServerArtifact artifact, ResourceRole role) {
    ResourcePermissionsRequest request = new ResourcePermissionsRequest();
    request.setOwner(new ResourcePermissionUser(user1.getId()));
    request.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(user2.getId()), role));
    BackendCallResult result = CedarDataServices.getInstance().getResourcePermissionServiceSession(user1Context)
        .updateResourcePermissions(artifact.getResourceId(), request);
    Assertions.assertFalse(result.isError(), "the grant should succeed");
  }

  /**
   * A valid re-share request, restating user 1 as owner and asking for nothing. It must be valid, or
   * the validator rejects the body with 400 before the authority to re-share is considered and the row
   * asserts nothing — the trap {@link FolderPermissionLevelMatrixTest#resharePermissionsBody()}
   * documents. Serialized from the real request object so the shape cannot drift.
   */
  private static String resharePermissionsBody() throws Exception {
    ResourcePermissionsRequest request = new ResourcePermissionsRequest();
    request.setOwner(new ResourcePermissionUser(user1.getId()));
    return JsonMapper.STRICT_MAPPER.writeValueAsString(request);
  }

  /** A replacement document for a denied content write. The check precedes validation, so it need not be valid. */
  private static String contentBody(Fixture fixture) {
    return JsonMapper.STRICT_MAPPER.createObjectNode()
        .put("@id", fixture.node().getId())
        .put("schema:name", "Overwritten By A Viewer")
        .toString();
  }

  private static String openBody(boolean open) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("isOpen", open).toString();
  }

  private static void changeOpenView(Fixture fixture, boolean open, String authorization) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + fixture.path()))
        .header("Authorization", authorization)
        .header("Content-Type", "application/merge-patch+json")
        .header("If-Match", "*")
        .method("PATCH", HttpRequest.BodyPublishers.ofString(openBody(open)))
        .build();
    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(200, response.statusCode(), "isOpen " + open + " on the " + fixture.label() + ": "
        + response.body());
  }

  private static ResourcePermissionServiceSession user2Permissions() {
    return CedarDataServices.getInstance().getResourcePermissionServiceSession(user2Context);
  }

  private static JsonNode details(Fixture fixture, String authorization) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + fixture.path() + "/details"))
        .header("Authorization", authorization)
        .GET()
        .build();
    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(200, response.statusCode(), fixture.label() + ": " + response.body());
    return JsonMapper.STRICT_MAPPER.readTree(response.body());
  }

}
