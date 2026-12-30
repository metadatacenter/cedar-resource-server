package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.server.security.model.auth.CedarPermission;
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
import org.metadatacenter.id.CedarFilesystemResourceId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerElement;
import org.metadatacenter.model.folderserver.basic.FolderServerField;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerGroup;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.GroupServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.SearchPermissionQueueEventType;
import org.metadatacenter.server.search.permission.SearchPermissionOutboxReader;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.server.security.model.auth.CedarGroupUserRequest;
import org.metadatacenter.server.security.model.auth.CedarGroupUsersRequest;
import org.metadatacenter.server.security.model.auth.CedarNodePermissionsWithExtract;
import org.metadatacenter.server.security.model.auth.CedarNodeUserPermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroup;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionGroupPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.user.CedarUser;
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
import java.util.function.Supplier;

/** HTTP round trips for Viewer, Editor, Manager, grants, and ownership transfer. */
@Tag("integration")
public class SharingRoundTripTest {

  static {
    // Must run before the test support boots the server, which reads the Neo4j env vars. Ports are
    // assigned by the OS, so they cannot collide with the dev server or another test in this module.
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

  private static CedarConfig cedarConfig;
  private static SearchPermissionOutboxReader outbox;
  private static CedarUser user1;
  private static CedarUser user2;
  private static CedarRequestContext user1Context;
  private static CedarRequestContext user2Context;
  private static CedarFolderId user1HomeId;
  private static String user1Header;
  private static String user2Header;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE);
    cedarConfig = CedarConfig.getInstance(environment);

    TestAuthUtil.installInMemoryUserService(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);

    outbox = new SearchPermissionOutboxReader(cedarConfig);
    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        outbox.enqueueService());

    user1 = TestAuthUtil.getTestUser1(cedarConfig);
    user2 = TestAuthUtil.getTestUser2(cedarConfig);
    user1Header = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    user2Header = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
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

  /** A Viewer grant remains Viewer throughout the REST and graph layers. */
  @Test
  public void sharingAsViewerGrantsViewerOnly() throws Exception {
    shareAndVerify(ResourceRole.VIEWER, "Share Read Folder");
  }

  /** An Editor grant remains distinct from both Viewer and Manager. */
  @Test
  public void sharingAsEditorGrantsEditingWithoutManagement() throws Exception {
    shareAndVerify(ResourceRole.EDITOR, "Share Editor Folder");
  }

  /** A Manager grant provides the complete role-based capability set. */
  @Test
  public void sharingAsManagerGrantsManagement() throws Exception {
    shareAndVerify(ResourceRole.MANAGER, "Share Write Folder");
  }

  /**
   * Sharing with a group over HTTP, so the group half of the request body is parsed too. The member
   * gains exactly what the group was granted.
   */
  @Test
  public void sharingWithAGroupGrantsThroughMembership() throws Exception {
    FolderServerFolder folder = folder("Share Group Folder");
    FolderServerGroup group = group("sharing-round-trip-group");

    ResourcePermissionsRequest request = ownedByUser1();
    request.getGroupPermissions().add(new ResourcePermissionGroupPermissionPair(
        new ResourcePermissionGroup(group.getId()), ResourceRole.VIEWER));

    HttpResponse<String> shared = send("PUT", permissionsPath(folder),
        JsonMapper.STRICT_MAPPER.writeValueAsString(request), user1Header);
    Assertions.assertEquals(200, shared.statusCode(), "sharing with a group should succeed: " + shared.body());

    // Read back through the typed model, which also stands as the regression test for the fix that
    // made it possible: CedarGroupExtract had no no-argument constructor, so deserializing a
    // permissions response containing a group grant failed outright. If that constructor is ever
    // removed, this line throws rather than quietly falling back to text matching.
    CedarNodePermissionsWithExtract acl = readAcl(folder);
    Assertions.assertEquals(1, acl.getGroupPermissions().size(),
        "the ACL should hold exactly the one group grant that was asked for");
    Assertions.assertEquals(ResourceRole.VIEWER, acl.getGroupPermissions().get(0).getRole(),
        "the group's granted level is not the one that was requested");
    Assertions.assertEquals(group.getId(), acl.getGroupPermissions().get(0).getGroup().getId(),
        "the grant is recorded against the wrong group");

    // The member gains Viewer through the group, and no more than that.
    Assertions.assertTrue(user2Permissions().userHasCapability(folder.getResourceId(), ResourceCapability.READ_RESOURCE),
        "a member of a group granted Viewer over HTTP should have read access");
    Assertions.assertFalse(user2Permissions().userHasCapability(folder.getResourceId(), ResourceCapability.UPDATE_RESOURCE),
        "a group Viewer grant made over HTTP must not confer edit access");
  }

  /**
   * The request shapes the HTTP validators exist to refuse. None of them is reachable when a
   * grant is applied through the session, which is why they were untested.
   */
  @Test
  public void malformedSharingRequestsAreRefused() throws Exception {
    FolderServerFolder folder = folder("Share Rejection Folder");

    // The same user twice, which leaves the intended level ambiguous.
    ResourcePermissionsRequest duplicate = ownedByUser1();
    duplicate.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(user2.getId()), ResourceRole.VIEWER));
    duplicate.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(user2.getId()), ResourceRole.MANAGER));
    expectRefusal(folder, JsonMapper.STRICT_MAPPER.writeValueAsString(duplicate), "a request naming one user twice",
        "uniqueConstraintCollision");

    // The owner also listed as a grantee, which would say two things about the same person.
    ResourcePermissionsRequest collision = ownedByUser1();
    collision.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(user1.getId()), ResourceRole.VIEWER));
    expectRefusal(folder, JsonMapper.STRICT_MAPPER.writeValueAsString(collision),
        "a request listing the owner as a grantee", "invalidData");

    String legacyProperty = "{\"userPermissions\":[{\"user\":{\"@id\":\"" + user2.getId()
        + "\"},\"permission\":\"read\"}],\"groupPermissions\":[]}";
    expectRefusal(folder, legacyProperty, "a request using the removed permission property", "invalidInput");

    String legacyValue = "{\"userPermissions\":[{\"user\":{\"@id\":\"" + user2.getId()
        + "\"},\"role\":\"write\"}],\"groupPermissions\":[]}";
    expectRefusal(folder, legacyValue, "a request using a legacy permission value as a role", "missingParameter");

    // A document leaving out a list, which removed every grant of that kind: {} cleared all of them.
    expectRefusal(folder, "{}", "a request naming neither user nor group grants", "invalidData");
    expectRefusal(folder, "{\"userPermissions\":[]}", "a request naming only user grants", "invalidData");
    expectRefusal(folder, "{\"groupPermissions\":[]}", "a request naming only group grants", "invalidData");

    // None of the refusals may have changed anything: user 2 still has no access at all.
    Assertions.assertFalse(user2Permissions().userHasCapability(folder.getResourceId(), ResourceCapability.READ_RESOURCE),
        "a refused sharing request must not have granted anything");
  }

  // ── the round trip ─────────────────────────────────────────────────────────

  /**
   * Shares the folder with user 2 at the given level over HTTP, then checks the result three ways: the
   * endpoint accepted it, the ACL it serves back names exactly that level, and user 2's effective
   * access is exactly what that level implies — no more.
   */
  private void shareAndVerify(ResourceRole level, String folderName) throws Exception {
    FolderServerFolder folder = folder(folderName);

    Assertions.assertFalse(user2Permissions().userHasCapability(folder.getResourceId(), ResourceCapability.READ_RESOURCE),
        "user 2 should start with no access, or the test proves nothing");

    ResourcePermissionsRequest request = ownedByUser1();
    request.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(user2.getId()), level));

    HttpResponse<String> shared = send("PUT", permissionsPath(folder),
        JsonMapper.STRICT_MAPPER.writeValueAsString(request), user1Header);
    Assertions.assertEquals(200, shared.statusCode(),
        "sharing at " + level + " should succeed: " + shared.body());

    // What the API says it did.
    CedarNodePermissionsWithExtract acl = readAcl(folder);
    List<CedarNodeUserPermission> granted = acl.getUserPermissions();
    Assertions.assertEquals(1, granted.size(),
        "the ACL should hold exactly the one grant that was asked for, but holds " + granted.size());
    Assertions.assertEquals(user2.getId(), granted.get(0).getUser().getId(),
        "the grant is recorded against the wrong user");
    Assertions.assertEquals(level, granted.get(0).getRole(),
        "the recorded level is not the one that was requested — a silently altered grant");
    Assertions.assertEquals(user1.getId(), acl.getOwner().getId(),
        "sharing must not have changed the owner");

    // What the graph actually enforces. The negative half is the point: asserting only that a Viewer
    // can read would pass just as well if Viewer had been quietly turned into Manager.
    boolean expectEdit = level == ResourceRole.EDITOR || level == ResourceRole.MANAGER;
    boolean expectManagement = level == ResourceRole.MANAGER;
    Assertions.assertTrue(user2Permissions().userHasCapability(folder.getResourceId(), ResourceCapability.READ_RESOURCE),
        "a grant of " + level + " should confer read access");
    Assertions.assertEquals(expectEdit,
        user2Permissions().userHasCapability(folder.getResourceId(), ResourceCapability.UPDATE_RESOURCE),
        "a grant of " + level + " conferred the wrong edit capability");
    Assertions.assertEquals(expectManagement,
        user2Permissions().userHasCapability(folder.getResourceId(), ResourceCapability.MANAGE_GRANTS),
        "a grant of " + level + " conferred the wrong grant-management capability");
    Assertions.assertFalse(user2Permissions().userIsOwnerOfResource(folder.getResourceId()),
        "sharing must never confer ownership");

    // What the search index will be told. Without this event the worker never rewrites the folder's
    // permission fields, and user 2 cannot find what they were just given.
    Assertions.assertEquals(List.of(SearchPermissionQueueEventType.FOLDER_PERMISSION_CHANGED),
        outbox.eventsFor(folder.getId()),
        "sharing the folder should record exactly one folder-permission event for the search index");
  }

  /**
   * Each malformed body is aimed at one rule, and the rule that refuses it says so with its own key. Any
   * 4xx is not enough: a body that passed its rule and failed later, as a 404 or a 409, would pass.
   */
  private void expectRefusal(FolderServerFolder folder, String body, String description, String errorKey)
      throws Exception {
    HttpResponse<String> response = send("PUT", permissionsPath(folder), body, user1Header);
    Assertions.assertEquals(400, response.statusCode(),
        description + " should have been refused as a bad request: " + response.body());
    Assertions.assertEquals(errorKey, JsonMapper.STRICT_MAPPER.readTree(response.body()).path("errorKey").asText(),
        description + " was refused by another rule: " + response.body());
  }


  // ── ownership: who may hand a resource over ───────────────────────────────

  /** A Manager may manage grants but may not transfer ownership. */
  @Test
  public void aManagerCannotTransferOwnership() throws Exception {
    List<Target> targets = new ArrayList<>();
    targets.add(folderTarget("Ownership Theft Folder"));
    targets.addAll(artifactTargets("theft"));

    for (Target target : targets) {
      grantToUser2(target, ResourceRole.MANAGER);
      Assertions.assertTrue(user2Permissions().userHasCapability(target.id(), ResourceCapability.MANAGE_GRANTS),
          "the Manager grant on the " + target.label() + " should have taken, or the test proves nothing");

      HttpResponse<String> attempt = transfer(target, user2.getId(), user2Header);
      Assertions.assertEquals(403, attempt.statusCode(),
          "a Manager transferring ownership of the " + target.label() + " should be refused, but got "
              + attempt.statusCode() + ": " + attempt.body());

      // The status is not the whole story. Confirm the graph still names user 1 as owner.
      Assertions.assertTrue(user1Permissions().userIsOwnerOfResource(target.id()),
          "the " + target.label() + " changed hands despite the refusal");
      Assertions.assertFalse(user2Permissions().userIsOwnerOfResource(target.id()),
          "the Manager became owner of the " + target.label() + " despite the refusal");
      Assertions.assertEquals(List.of(), outbox.eventsFor(target.id().getId()),
          "a refused transfer of the " + target.label() + " must not tell the search index anything changed");
    }
  }

  /** A Viewer may not transfer ownership. */
  @Test
  public void aViewerCannotTransferOwnership() throws Exception {
    Target target = folderTarget("Ownership Read Grantee Folder");
    grantToUser2(target, ResourceRole.VIEWER);

    HttpResponse<String> attempt = transfer(target, user2.getId(), user2Header);
    Assertions.assertEquals(403, attempt.statusCode(),
        "a Viewer transferring ownership should be refused, but got " + attempt.statusCode());
    Assertions.assertTrue(user1Permissions().userIsOwnerOfResource(target.id()),
        "the folder changed hands despite the refusal");
  }

  @Test
  public void ownershipTransferRequiresAnotherUser() throws Exception {
    Target target = folderTarget("Ownership Self Transfer Folder");

    HttpResponse<String> response = transfer(target, user1.getId(), user1Header);

    Assertions.assertEquals(400, response.statusCode(),
        "transferring ownership to the current owner should be rejected: " + response.body());
    Assertions.assertTrue(user1Permissions().userIsOwnerOfResource(target.id()),
        "a rejected self-transfer must leave the owner unchanged");
  }

  @Test
  public void ownershipTransferRequiresTheCurrentAclRevision() throws Exception {
    Target target = folderTarget("Ownership Revision Folder");

    HttpResponse<String> acl = send("GET", target.permissionsPath(), null, user1Header);
    String originalEtag = acl.headers().firstValue("ETag").orElseThrow();
    grantToUser2(target, ResourceRole.VIEWER);

    HttpResponse<String> stale = transfer(target, user2.getId(), user1Header, originalEtag);
    Assertions.assertEquals(412, stale.statusCode(),
        "a transfer based on a stale ACL should be rejected: " + stale.body());
    Assertions.assertTrue(user1Permissions().userIsOwnerOfResource(target.id()),
        "a stale transfer must leave the owner unchanged");

    HttpResponse<String> missing = transfer(target, user2.getId(), user1Header, null);
    Assertions.assertEquals(428, missing.statusCode(),
        "a transfer without If-Match should be rejected: " + missing.body());
    Assertions.assertTrue(user1Permissions().userIsOwnerOfResource(target.id()),
        "a transfer without a precondition must leave the owner unchanged");
    Assertions.assertEquals(List.of(), outbox.eventsFor(target.id().getId()),
        "a refused transfer must not tell the search index anything changed");
  }

  /**
   * The owner may transfer a resource and keeps reaching it afterwards if it stays in their tree.
   * The owner field moves; effective access does not, because the donor still owns the parent and
   * permissions inherit downwards.
   */
  @Test
  public void transferMovesOwnershipButNotInheritedAccess() throws Exception {
    Target target = folderTarget("Ownership Transfer Folder");

    // Give the recipient a direct grant first. Transfer must remove that redundant grant while
    // replacing the owner in the same graph transaction.
    grantToUser2(target, ResourceRole.VIEWER);
    HttpResponse<String> handover = transfer(target, user2.getId(), user1Header);
    Assertions.assertEquals(200, handover.statusCode(),
        "the owner should be able to transfer ownership: " + handover.body());

    Assertions.assertTrue(user2Permissions().userIsOwnerOfResource(target.id()),
        "user 2 should own the folder after the transfer");
    Assertions.assertTrue(user2Permissions().userHasCapability(target.id(), ResourceCapability.UPDATE_RESOURCE),
        "the new owner should have write access");

    Assertions.assertFalse(user1Permissions().userIsOwnerOfResource(target.id()),
        "the previous owner should no longer be the owner");
    Assertions.assertEquals(List.of(SearchPermissionQueueEventType.FOLDER_PERMISSION_CHANGED),
        outbox.eventsFor(target.id().getId()),
        "the transfer should record exactly one folder-permission event for the search index");

    // But they have not lost access, and this is the part worth knowing. Transferring ownership
    // grants nothing back to user 1 directly — yet the folder still sits inside
    // user 1's home folder, which user 1 still owns, and permissions inherit down
    // (WorkspacePermissionInheritanceIntegrationTest.viewerGrantOnTopFolderReachesEveryDescendant). So
    // transferring ownership of something inside your own tree moves the owner field without moving
    // effective control: the recipient owns it, and the donor still reaches it through the parent.
    //
    // "Transfer ownership" therefore does not mean "give it away" unless the resource also leaves the
    // donor's tree. Worth stating plainly in a permissions document, because both parties are likely
    // to assume otherwise — the donor that they have relinquished it, the recipient that they now have
    // it to themselves.
    Assertions.assertTrue(user1Permissions().userHasCapability(target.id(), ResourceCapability.READ_RESOURCE),
        "the previous owner should still reach the folder through the home folder they own");
    Assertions.assertTrue(user1Permissions().userHasCapability(target.id(), ResourceCapability.UPDATE_RESOURCE),
        "inherited access from the owned parent should still carry write");

    // Which means the previous owner can still read the ACL, unlike a stranger.
    HttpResponse<String> asOldOwner = send("GET", target.permissionsPath(), null, user1Header);
    Assertions.assertEquals(200, asOldOwner.statusCode(),
        "the previous owner still has inherited access, so the ACL should still be readable to them: "
            + asOldOwner.body());

    HttpResponse<String> asNewOwner = send("GET", target.permissionsPath(), null, user2Header);
    Assertions.assertEquals(200, asNewOwner.statusCode(),
        "the new owner should be able to read the ACL: " + asNewOwner.body());
    CedarNodePermissionsWithExtract acl =
        JsonMapper.STRICT_MAPPER.readValue(asNewOwner.body(), CedarNodePermissionsWithExtract.class);
    Assertions.assertEquals(user2.getId(), acl.getOwner().getId(),
        "the ACL should name the new owner");
    Assertions.assertTrue(acl.getUserPermissions().stream()
            .noneMatch(grant -> user2.getId().equals(grant.getUser().getId())),
        "the new owner must not also retain a direct role grant on the same resource");
  }

  /**
   * The owner may transfer every kind of artifact. The new owner holds it in the graph and in the ACL
   * the endpoint serves, and the search index is told that its permissions changed.
   */
  @Test
  public void theOwnerTransfersEachKindOfArtifact() throws Exception {
    for (Target target : artifactTargets("handover")) {
      HttpResponse<String> handover = transfer(target, user2.getId(), user1Header);
      Assertions.assertEquals(200, handover.statusCode(),
          "the owner should be able to transfer the " + target.label() + ": " + handover.body());
      CedarNodePermissionsWithExtract served =
          JsonMapper.STRICT_MAPPER.readValue(handover.body(), CedarNodePermissionsWithExtract.class);
      Assertions.assertEquals(user2.getId(), served.getOwner().getId(),
          "the transfer's answer should name the new owner of the " + target.label());

      Assertions.assertTrue(user2Permissions().userIsOwnerOfResource(target.id()),
          "user 2 should own the " + target.label() + " after the transfer");
      Assertions.assertFalse(user1Permissions().userIsOwnerOfResource(target.id()),
          "user 1 should no longer own the " + target.label());
      Assertions.assertEquals(List.of(SearchPermissionQueueEventType.RESOURCE_PERMISSION_CHANGED),
          outbox.eventsFor(target.id().getId()),
          "the transfer should record exactly one resource-permission event for the " + target.label());
    }
  }

  // ── version history: which releases a caller is told about ────────────────

  /**
   * The version history lists only the releases the caller can read, for every versioned kind. User 2 may
   * read the first two of three releases, so both of their histories end at the second. The third is absent
   * from the list, the count and the rest of the answer. The owner still sees all three.
   */
  @Test
  public void versionHistoryListsOnlyReadableReleases() throws Exception {
    for (Series series : releaseSeries("readable")) {
      grantToUser2(series.releases().get(0), ResourceRole.VIEWER);
      grantToUser2(series.releases().get(1), ResourceRole.VIEWER);

      assertHistory(series, 0, user1Header, List.of(2, 1, 0));
      assertHistory(series, 0, user2Header, List.of(1, 0));
      assertHistory(series, 1, user2Header, List.of(1, 0));
      Assertions.assertEquals(403, send("GET", series.versionsPath(2), null, user2Header).statusCode(),
          "the history of an unreadable " + series.kind() + " release should be refused");
    }
  }

  /** A release the caller cannot read is left out wherever it stands in the series, not only at its newest end. */
  @Test
  public void versionHistoryOmitsAnUnreadableReleaseBetweenReadableOnes() throws Exception {
    for (Series series : releaseSeries("gap")) {
      grantToUser2(series.releases().get(0), ResourceRole.VIEWER);
      grantToUser2(series.releases().get(2), ResourceRole.VIEWER);

      assertHistory(series, 0, user2Header, List.of(2, 0));
      assertHistory(series, 2, user2Header, List.of(2, 0));
    }
  }

  /** Withdrawing a grant removes the release from the history at once. */
  @Test
  public void versionHistoryFollowsAWithdrawnGrant() throws Exception {
    Series series = releaseSeries("withdrawn").get(0);
    grantToUser2(series.releases().get(0), ResourceRole.VIEWER);
    grantToUser2(series.releases().get(1), ResourceRole.VIEWER);
    assertHistory(series, 0, user2Header, List.of(1, 0));

    BackendCallResult withdrawn = CedarDataServices.getInstance().getResourcePermissionServiceSession(user1Context)
        .updateResourcePermissions(series.releases().get(1).id(), ownedByUser1());
    Assertions.assertFalse(withdrawn.isError(), "the grant should be withdrawn");

    assertHistory(series, 0, user2Header, List.of(0));
  }

  private static final List<String> RELEASES = List.of("1.0.0", "1.1.0", "2.0.0");

  /** Three published releases of one artifact, oldest first, owned by user 1. */
  private record Series(String kind, String prefix, List<Target> releases) {
    String versionsPath(int release) {
      return prefix + "/" + URLEncoder.encode(releases.get(release).id().getId(), StandardCharsets.UTF_8) + "/versions";
    }
  }

  /** One series of each versioned kind. */
  private static List<Series> releaseSeries(String tag) {
    record Kind(String label, String prefix, CedarResourceType type, Supplier<FolderServerSchemaArtifact> factory) {
    }
    List<Kind> kinds = List.of(
        new Kind("template", "/templates", CedarResourceType.TEMPLATE, FolderServerTemplate::new),
        new Kind("element", "/template-elements", CedarResourceType.ELEMENT, FolderServerElement::new),
        new Kind("field", "/template-fields", CedarResourceType.FIELD, FolderServerField::new),
        new Kind("value constraint", "/value-constraints", CedarResourceType.VALUE_CONSTRAINT,
            org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint::new));

    List<Series> series = new ArrayList<>();
    for (Kind kind : kinds) {
      List<Target> releases = new ArrayList<>();
      for (String version : RELEASES) {
        boolean newest = version.equals(RELEASES.get(RELEASES.size() - 1));
        FolderServerSchemaArtifact release = kind.factory().get();
        release.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(kind.type()));
        release.setName(releaseName(tag, kind.label(), version));
        release.setDescription("Created by SharingRoundTripTest");
        release.setVersion(version);
        release.setPublicationStatus("bibo:published");
        release.setLatestVersion(newest);
        release.setLatestDraftVersion(false);
        release.setLatestPublishedVersion(newest);
        if (!releases.isEmpty()) {
          release.setPreviousVersion(org.metadatacenter.id.CedarUntypedSchemaArtifactId.build(
              releases.get(releases.size() - 1).id().getId()));
        }
        FolderServerArtifact created = CedarDataServices.getInstance().getFolderServiceSession(user1Context)
            .createResourceAsChildOfId(release, user1HomeId);
        Assertions.assertNotNull(created, "the fixture " + kind.label() + " " + version + " should be created");
        releases.add(new Target(kind.label() + " " + version, null, created.getResourceId()));
      }
      series.add(new Series(kind.label(), kind.prefix(), releases));
    }
    return series;
  }

  private static String releaseName(String tag, String kind, String version) {
    return "History " + tag + " " + kind + " release " + version;
  }

  /** Reads the history of one release and checks that it lists exactly the expected ones, in order. */
  private static void assertHistory(Series series, int release, String authHeader, List<Integer> expected)
      throws Exception {
    HttpResponse<String> response = send("GET", series.versionsPath(release), null, authHeader);
    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode history = JsonMapper.STRICT_MAPPER.readTree(response.body());
    List<String> listed = new ArrayList<>();
    history.path("resources").forEach(row -> listed.add(row.path("@id").asText()));
    Assertions.assertEquals(expected.stream().map(index -> series.releases().get(index).id().getId()).toList(), listed,
        "the history of the " + series.releases().get(release).label() + " lists the wrong releases");
    Assertions.assertEquals(expected.size(), history.path("totalCount").asInt(),
        "the count should describe the list the caller received");
    for (int index = 0; index < RELEASES.size(); index++) {
      if (!expected.contains(index)) {
        Assertions.assertFalse(response.body().contains(" release " + RELEASES.get(index)),
            "the answer should not name the unreadable " + series.releases().get(index).label());
      }
    }
  }

  // ── fixtures and helpers ───────────────────────────────────────────────────

  /** A resource under test: its permissions path and the graph id to check ownership against. */
  private record Target(String label, String permissionsPath, CedarFilesystemResourceId id) {
  }

  private static Target folderTarget(String name) {
    FolderServerFolder newFolder = new FolderServerFolder();
    newFolder.setName(name);
    newFolder.setDescription("Created by OwnershipTransferTest");
    CedarFolderId newFolderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    FolderServerFolder created = CedarDataServices.getInstance().getFolderServiceSession(user1Context)
        .createFolderAsChildOfId(newFolder, user1HomeId, newFolderId);
    Assertions.assertNotNull(created, "the fixture folder should be created");
    return new Target("folder", "/folders/"
        + URLEncoder.encode(created.getId(), StandardCharsets.UTF_8) + "/permissions", created.getResourceId());
  }

  /** One artifact of each type, owned by user 1. */
  private static List<Target> artifactTargets(String tag) {
    record Type(String label, String prefix, CedarResourceType type, Supplier<FolderServerArtifact> factory) {
    }
    List<Type> types = List.of(
        new Type("template", "/templates", CedarResourceType.TEMPLATE, FolderServerTemplate::new),
        new Type("element", "/template-elements", CedarResourceType.ELEMENT, FolderServerElement::new),
        new Type("value constraint", "/value-constraints", CedarResourceType.VALUE_CONSTRAINT,
            org.metadatacenter.model.folderserver.basic.FolderServerValueConstraint::new),
        new Type("field", "/template-fields", CedarResourceType.FIELD, FolderServerField::new),
        new Type("instance", "/template-instances", CedarResourceType.INSTANCE, FolderServerInstance::new));

    List<Target> targets = new ArrayList<>();
    for (Type type : types) {
      FolderServerArtifact artifact = type.factory().get();
      artifact.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(type.type()));
      artifact.setName("Ownership " + tag + " " + type.label());
      artifact.setDescription("Created by OwnershipTransferTest");
      if (artifact instanceof FolderServerSchemaArtifact schema) {
        schema.setVersion("1.0.0");
        schema.setPublicationStatus("bibo:draft");
        schema.setLatestVersion(true);
        schema.setLatestDraftVersion(true);
        schema.setLatestPublishedVersion(false);
      }
      FolderServerArtifact created = CedarDataServices.getInstance().getFolderServiceSession(user1Context)
          .createResourceAsChildOfId(artifact, user1HomeId);
      Assertions.assertNotNull(created, "the fixture " + type.label() + " should be created");
      targets.add(new Target(type.label(), type.prefix() + "/"
          + URLEncoder.encode(created.getId(), StandardCharsets.UTF_8) + "/permissions",
          created.getResourceId()));
    }
    return targets;
  }

  private static void grantToUser2(Target target, ResourceRole permission) {
    ResourcePermissionsRequest request = new ResourcePermissionsRequest();
    request.setOwner(new ResourcePermissionUser(user1.getId()));
    request.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(user2.getId()), permission));
    BackendCallResult result = CedarDataServices.getInstance().getResourcePermissionServiceSession(user1Context)
        .updateResourcePermissions(target.id(), request);
    Assertions.assertFalse(result.isError(), "the grant on the " + target.label() + " should succeed");
  }

  private static ResourcePermissionServiceSession user1Permissions() {
    return CedarDataServices.getInstance().getResourcePermissionServiceSession(user1Context);
  }



  private static ResourcePermissionsRequest ownedByUser1() {
    ResourcePermissionsRequest request = new ResourcePermissionsRequest();
    request.setOwner(new ResourcePermissionUser(user1.getId()));
    return request;
  }

  private static String permissionsPath(FolderServerFolder folder) {
    return "/folders/" + URLEncoder.encode(folder.getId(), StandardCharsets.UTF_8) + "/permissions";
  }

  /** The ACL as the endpoint serves it, deserialized into the type it returns. */
  private static CedarNodePermissionsWithExtract readAcl(FolderServerFolder folder) throws Exception {
    HttpResponse<String> response = send("GET", permissionsPath(folder), null, user1Header);
    Assertions.assertEquals(200, response.statusCode(),
        "the owner should be able to read the ACL back: " + response.body());
    return JsonMapper.STRICT_MAPPER.readValue(response.body(), CedarNodePermissionsWithExtract.class);
  }

  private static FolderServerFolder folder(String name) {
    FolderServerFolder newFolder = new FolderServerFolder();
    newFolder.setName(name);
    newFolder.setDescription("Created by SharingRoundTripTest");
    CedarFolderId newFolderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    FolderServerFolder created = CedarDataServices.getInstance().getFolderServiceSession(user1Context)
        .createFolderAsChildOfId(newFolder, user1HomeId, newFolderId);
    Assertions.assertNotNull(created, "the fixture folder should be created");
    return created;
  }

  private static FolderServerGroup group(String name) {
    GroupServiceSession groups = CedarDataServices.getInstance().getGroupServiceSession(user1Context);
    FolderServerGroup created = groups.createGroup(name, "Created by SharingRoundTripTest");
    Assertions.assertNotNull(created, "the fixture group should be created");

    CedarGroupUsersRequest membership = new CedarGroupUsersRequest();
    membership.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(user1.getId()), true, true));
    membership.getUsers().add(new CedarGroupUserRequest(new ResourcePermissionUser(user2.getId()), false, true));
    BackendCallResult result = groups.updateGroupUsers(created.getResourceId(), membership);
    Assertions.assertFalse(result.isError(), "the fixture membership should be established");
    return created;
  }

  private static ResourcePermissionServiceSession user2Permissions() {
    return CedarDataServices.getInstance().getResourcePermissionServiceSession(user2Context);
  }

  private static HttpResponse<String> transfer(Target target, String newOwnerId, String authHeader)
      throws Exception {
    return transfer(target, newOwnerId, authHeader, "*");
  }

  private static HttpResponse<String> transfer(Target target, String newOwnerId, String authHeader,
                                               String ifMatch) throws Exception {
    String body = JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of(
        "newOwnerId", newOwnerId));
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort()
            + "/" + org.metadatacenter.id.CedarResourceAddress.selector(target.id().getId()) + "/permissions"))
        .header("Content-Type", "application/json")
        .header("Authorization", authHeader);
    if (ifMatch != null) {
      builder.header("If-Match", ifMatch);
    }
    builder.method("PATCH", HttpRequest.BodyPublishers.ofString(body));
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> send(String method, String path, String body, String authHeader)
      throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Content-Type", "application/json");
    if (authHeader != null) {
      builder.header("Authorization", authHeader);
    }
    if (("PUT".equals(method) && path.endsWith("/permissions"))
        || ("PATCH".equals(method) && path.endsWith("/permissions"))) {
      builder.header("If-Match", "*");
    }
    builder.method(method, body == null
        ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofString(body));
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  public void transferDoesNotRequireDefinitionUpdatePermission() throws Exception {
    Target target = artifactTargets("transferWithoutUpdate").stream()
        .filter(t -> t.label().equals("value constraint")).findFirst().orElseThrow();
    var users = TestAuthUtil.getInMemoryUserService(cedarConfig);
    var id = CedarUserId.build(user1.getId());
    var original = List.copyOf(user1.getPermissions());
    var reduced = new java.util.ArrayList<>(original);
    Assertions.assertTrue(reduced.remove(CedarPermission.VALUE_CONSTRAINT_UPDATE.getPermissionName()));
    try {
      users.replaceRolesAndPermissions(id, user1.getRoles(), reduced);
      Assertions.assertEquals(428, transfer(target, user2.getId(), user1Header, null).statusCode());
      Assertions.assertEquals(200, transfer(target, user2.getId(), user1Header).statusCode());
      Assertions.assertTrue(user2Permissions().userIsOwnerOfResource(target.id()));
    } finally {
      users.replaceRolesAndPermissions(id, user1.getRoles(), original);
    }
  }
}
