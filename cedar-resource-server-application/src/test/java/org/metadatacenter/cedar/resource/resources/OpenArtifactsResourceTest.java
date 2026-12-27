package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.*;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.ArtifactServiceConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.*;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
class OpenArtifactsResourceTest {
  private static HttpServer artifact;
  /**
   * Every GET the stub artifact server has received. The server's background relays also read
   * documents from it. In a reused Surefire fork they retry projection jobs that earlier test classes
   * left in the shared graph, at any moment. The assertions therefore read only the requests that
   * identify the artifact under test, never a count of all requests.
   */
  private static final Queue<Upstream> upstream = new ConcurrentLinkedQueue<>();
  private static final AtomicInteger upstreamStatus = new AtomicInteger(200);

  /** One GET the stub artifact server received. */
  private record Upstream(String path, String auth, String serviceKey) {
  }

  static {
    try {
      artifact = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      artifact.createContext("/", exchange -> {
        if (!"GET".equals(exchange.getRequestMethod())) {
          // A reused Surefire fork can still hold pending outbox jobs whose background relay
          // sends DELETE/POST here; defer them without polluting GET call assertions.
          exchange.sendResponseHeaders(503, -1);
          exchange.close();
          return;
        }
        upstream.add(new Upstream(exchange.getRequestURI().getRawPath(),
            exchange.getRequestHeaders().getFirst("Authorization"),
            exchange.getRequestHeaders().getFirst(ArtifactServiceConfig.HEADER)));
        byte[] body = "{\"schema:name\":\"Open fixture\"}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(upstreamStatus.get(), body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      });
      artifact.start();
      EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
          "CEDAR_RESOURCE_HTTP_PORT", "0", "CEDAR_RESOURCE_ADMIN_PORT", "0",
          "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
          "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifact.getAddress().getPort()),
          "CEDAR_REDIS_PERSISTENT_PORT", "1",
          "CEDAR_OPENSEARCH_HOST", "127.0.0.1",
          "CEDAR_OPENSEARCH_REST_PORT", "1"));
    } catch (Exception e) { throw new ExceptionInInitializerError(e); }
  }
  private static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));
  private static final HttpClient CLIENT = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10))
      .build();
  private static CedarConfig config;
  private static FolderServiceSession folders;
  private static CedarFolderId home, openChild;
  private static String ownerAuth;

  @BeforeAll static void start() throws Exception {
    SERVER.before();
    config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(config);
    EmbeddedCedarNeo4j.seed(config);
    var user = TestAuthUtil.getTestUser1(config);
    ownerAuth = user.getFirstApiKeyAuthHeader();
    folders = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(user));
    home = folders.findHomeFolderOf().getResourceId();
    FolderServerFolder ancestor = folder(home);
    assertTrue(folders.setOpen(ancestor.getResourceId()));
    openChild = folder(ancestor.getResourceId()).getResourceId();
  }
  @AfterAll static void stop() { SERVER.after(); artifact.stop(0); }

  @Test void everyFamilyUsesOnlyExplicitOrInheritedOpennessRegardlessOfCaller() throws Exception {
    upstreamStatus.set(200);
    for (CedarResourceType type : List.of(CedarResourceType.TEMPLATE, CedarResourceType.ELEMENT,
        CedarResourceType.FIELD, CedarResourceType.INSTANCE, CedarResourceType.VALUE_CONSTRAINT)) {
      FolderServerArtifact privateArtifact = create(type, home);
      String id = privateArtifact.getId();
      for (String auth : Arrays.asList(null, ownerAuth, "apiKey invalid")) {
        assertEquals(401, get(type, id, auth).statusCode(), "Private artifacts stay private even for their owner");
        assertEquals(List.of(), upstreamFor(id), "Deny before fetching a document");
      }
      assertTrue(folders.setOpen(org.metadatacenter.id.CedarArtifactId.build(id, type)));
      for (String auth : Arrays.asList(null, ownerAuth, "apiKey invalid")) {
        var response = get(type, id, auth);
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
        Upstream fetched = lastFor(id);
        assertEquals(config.getArtifactService().getApiKey(), fetched.serviceKey());
        assertNotEquals(ownerAuth, fetched.auth());
        assertNotEquals("apiKey invalid", fetched.auth());
        assertNotNull(fetched.auth());
      }
      String bare = id.substring(id.lastIndexOf('/') + 1);
      assertEquals(200, get(type, bare, null).statusCode());
      assertEquals("/" + type.getPrefix() + "/" + bare, lastFor(id).path());
      assertTrue(folders.setNotOpen(org.metadatacenter.id.CedarArtifactId.build(id, type)));
      assertEquals(401, get(type, id, ownerAuth).statusCode(), "Revocation is immediately effective");

      var inherited = create(type, openChild);
      assertEquals(200, get(type, inherited.getId(), null).statusCode());
      String missing = UUID.randomUUID().toString();
      assertEquals(404, get(type, missing, ownerAuth).statusCode());
      assertEquals(List.of(), upstreamFor(missing));
    }
  }

  @Test void preservesArtifactMissingAndUnavailableWithoutRetry() throws Exception {
    var open = create(CedarResourceType.TEMPLATE, openChild);
    try {
      for (int code : List.of(404, 503)) {
        upstreamStatus.set(code);
        int before = upstreamFor(open.getId()).size();
        var response = get(CedarResourceType.TEMPLATE, open.getId(), null);
        assertEquals(code, response.statusCode(), response.body());
        assertEquals(before + 1, upstreamFor(open.getId()).size());
      }
    } finally {
      upstreamStatus.set(200);
    }
  }

  @Test void movingASubtreeOutAndBackRechecksAnonymousReadsAndKeepsDirectGrants() throws Exception {
    upstreamStatus.set(200);
    var branch = folder(openChild).getResourceId();
    var resource = create(CedarResourceType.TEMPLATE, branch);
    var id = org.metadatacenter.id.CedarTemplateId.build(resource.getId());
    var reader = TestAuthUtil.getTestUser2(config);
    var grant = new org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest();
    grant.setOwner(new org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser(
        TestAuthUtil.getTestUser1(config).getId()));
    grant.getUserPermissions().add(new org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair(
        new org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser(reader.getId()),
        org.metadatacenter.server.security.model.permission.resource.ResourceRole.VIEWER));
    var permissions = CedarDataServices.getInstance().getResourcePermissionServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(config)));
    assertFalse(permissions.updateResourcePermissions(id, grant).isError());
    for (var parent : List.of(home, openChild, home)) {
      assertTrue(folders.moveFolder(branch, parent));
      assertEquals(parent.equals(home) ? 401 : 200, get(CedarResourceType.TEMPLATE, id.getId(), null).statusCode());
      String path = "/templates/" + URLEncoder.encode(id.getId(), StandardCharsets.UTF_8);
      for (String suffix : List.of("", "?format=yaml")) {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + SERVER.getLocalPort() + path + suffix))
            .header("Authorization", reader.getFirstApiKeyAuthHeader()).GET().build();
        assertEquals(200, CLIENT.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(),
            "the explicit reader keeps content and export access after the move");
      }
    }
  }

  @Test void inheritedConstraintListingUsesTheSameProjectionAndFilterForCounts() throws Exception {
    var parent = folder(openChild);
    create(CedarResourceType.FIELD, parent.getResourceId());
    var child = create(CedarResourceType.VALUE_CONSTRAINT, parent.getResourceId());
    var page = getFolder(parent.getId(), null, "?resource_types=value-constraint&limit=1");
    assertEquals(200, page.statusCode(), page.body());
    JsonNode body = JsonMapper.STRICT_MAPPER.readTree(page.body());
    assertEquals(1, body.path("totalCount").asInt());
    assertEquals(child.getId(), body.at("/resources/0/@id").asText());
    assertEquals(Set.of("@id", "resourceType", "schema:name", "pav:version", "bibo:status"),
        fieldNames(body.at("/resources/0")));
    assertTrue(body.at("/paging/first").asText().contains("value-constraint"));
  }

  @Test void aFolderInsideAnOpenTreeListsOnlyThePublicProjection() throws Exception {
    FolderServerFolder listed = folder(openChild);
    FolderServerArtifact child = create(CedarResourceType.TEMPLATE, listed.getResourceId());

    var response = getFolder(listed.getId(), null, "");
    assertEquals(200, response.statusCode(), response.body());
    assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
    JsonNode body = JsonMapper.STRICT_MAPPER.readTree(response.body());
    assertEquals(1, body.path("totalCount").asInt(), response.body());
    assertEquals("folder-content", body.path("nodeListQueryType").asText(), response.body());

    JsonNode summary = body.path("resources").path(0);
    assertEquals(child.getId(), summary.path("@id").asText(), response.body());
    assertEquals("template", summary.path("resourceType").asText(), response.body());
    assertEquals("Open fixture", summary.path("schema:name").asText(), response.body());
    assertEquals("1.0.0", summary.path("pav:version").asText(), response.body());
    assertEquals("bibo:draft", summary.path("bibo:status").asText(), response.body());
    assertEquals(Set.of("@id", "resourceType", "schema:name", "pav:version", "bibo:status"), fieldNames(summary));

    assertTrue(body.path("pathInfo").size() > 1, response.body());
    for (JsonNode segment : body.path("pathInfo")) {
      assertEquals(Set.of("@id", "schema:name"), fieldNames(segment), response.body());
      assertEquals(200, getFolder(segment.path("@id").asText(), null, "").statusCode(),
          "Every folder on the path can be read by anyone");
    }
    assertEquals(listed.getId(), body.path("pathInfo").path(body.path("pathInfo").size() - 1).path("@id").asText());
    assertEquals(listed.getId(), body.at("/folder/@id").asText(), response.body());
    assertEquals(listed.getName(), body.at("/folder/schema:name").asText(), response.body());
    assertFalse(body.path("folder").has("schema:description"), "A folder without a description states none");
    for (String disclosure : List.of("activeUserCanRead", "currentUserPermissions", "ownedBy")) {
      assertFalse(response.body().contains(disclosure), disclosure + " in " + response.body());
    }
    assertTrue(body.path("paging").path("first").asText().contains("/open/folders/"), response.body());
  }

  @Test void anOpenFolderStatesItsDescription() throws Exception {
    var described = new FolderServerFolder();
    described.setName("Described folder " + UUID.randomUUID());
    described.setDescription("Water levels from the harbour's tide stations");
    FolderServerFolder listed = folders.createFolderAsChildOfId(described, openChild,
        config.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class));

    JsonNode body = JsonMapper.STRICT_MAPPER.readTree(getFolder(listed.getId(), null, "").body());
    assertEquals("Water levels from the harbour's tide stations", body.at("/folder/schema:description").asText());
  }

  /** The path starts at the highest open folder, so no private folder above it, a home folder least of all, is named. */
  @Test void thePathLeavesOutThePrivateFoldersAboveTheHighestOpenOne() throws Exception {
    FolderServerFolder closed = folder(home);
    FolderServerFolder top = folder(closed.getResourceId());
    FolderServerFolder middle = folder(top.getResourceId());
    FolderServerFolder listed = folder(middle.getResourceId());
    String homeName = folders.findFolderById(home).getName();

    assertTrue(folders.setOpen(listed.getResourceId()));
    assertPath(listed, closed.getName(), homeName, listed);
    assertTrue(folders.setOpen(top.getResourceId()));
    assertPath(listed, closed.getName(), homeName, top, middle, listed);
    assertTrue(folders.setNotOpen(top.getResourceId()));
    assertPath(listed, closed.getName(), homeName, listed);
  }

  private void assertPath(FolderServerFolder listed, String privateName, String homeName, FolderServerFolder... path)
      throws Exception {
    var response = getFolder(listed.getId(), null, "");
    assertEquals(200, response.statusCode(), response.body());
    JsonNode segments = JsonMapper.STRICT_MAPPER.readTree(response.body()).path("pathInfo");
    assertEquals(path.length, segments.size(), response.body());
    for (int i = 0; i < path.length; i++) {
      assertEquals(path[i].getId(), segments.path(i).path("@id").asText(), response.body());
      assertEquals(path[i].getName(), segments.path(i).path("schema:name").asText(), response.body());
    }
    assertFalse(response.body().contains(privateName), response.body());
    assertFalse(response.body().contains(homeName), response.body());
  }

  @Test void aChildFolderSummaryCarriesNoVersion() throws Exception {
    FolderServerFolder parent = folder(openChild);
    FolderServerFolder child = folder(parent.getResourceId());

    var response = getFolder(parent.getId(), null, "");
    assertEquals(200, response.statusCode(), response.body());
    JsonNode summary = JsonMapper.STRICT_MAPPER.readTree(response.body()).path("resources").path(0);
    assertEquals(child.getId(), summary.path("@id").asText(), response.body());
    assertEquals(Set.of("@id", "resourceType", "schema:name"), fieldNames(summary), response.body());
  }

  @Test void aPrivateFolderIsRefusedToEveryCallerAndDisclosesNothing() throws Exception {
    FolderServerFolder closed = folder(home);
    for (String auth : Arrays.asList(null, ownerAuth, "apiKey invalid")) {
      var response = getFolder(closed.getId(), auth, "");
      assertEquals(401, response.statusCode(), "A private folder stays private even for its owner");
      JsonNode body = JsonMapper.STRICT_MAPPER.readTree(response.body());
      for (String disclosure : List.of("resources", "pathInfo", "totalCount", "nodeListQueryType")) {
        assertFalse(body.has(disclosure), disclosure + " in " + response.body());
      }
      assertFalse(response.body().contains(closed.getName()), response.body());
    }
    assertEquals(401, getFolder(closed.getId(), null, "?limit=0").statusCode(),
        "Openness is decided before any parameter is read");
  }

  @Test void folderOpennessIsReadOnEveryRequest() throws Exception {
    FolderServerFolder subject = folder(home);
    assertEquals(401, getFolder(subject.getId(), null, "").statusCode());
    assertTrue(folders.setOpen(subject.getResourceId()));
    assertEquals(200, getFolder(subject.getId(), null, "").statusCode());
    String bare = subject.getId().substring(subject.getId().lastIndexOf('/') + 1);
    assertEquals(200, getFolder(bare, null, "").statusCode(), "A bare identifier names the same folder");
    assertTrue(folders.setNotOpen(subject.getResourceId()));
    assertEquals(401, getFolder(subject.getId(), null, "").statusCode(), "Revocation is immediately effective");
  }

  @Test void aMissingFolderIsNotFoundAndABadParameterIsRefused() throws Exception {
    var missing = getFolder(UUID.randomUUID().toString(), null, "");
    assertEquals(404, missing.statusCode(), missing.body());
    assertEquals(CedarErrorKey.FOLDER_NOT_FOUND.getValue(),
        JsonMapper.STRICT_MAPPER.readTree(missing.body()).path("errorKey").asText(), missing.body());
    FolderServerFolder open = folder(openChild);
    assertEquals(400, getFolder(open.getId(), null, "?limit=501").statusCode());
  }

  /**
   * An expansion decides whether the value constraint is open before it reads any parameter. A closed one answers
   * 401, uncached, whatever its parameters say, a malformed number or flag included, and whoever asks. An open one
   * refuses a malformed or out-of-range parameter with 400. Neither refusal reads the document.
   */
  @Test void anExpansionDecidesOpennessBeforeItReadsAnyParameter() throws Exception {
    var closed = create(CedarResourceType.VALUE_CONSTRAINT, home);
    var open = create(CedarResourceType.VALUE_CONSTRAINT, openChild);
    List<String> malformed = List.of("?limit=abc", "?count=1.5", "?offset=x", "?activeOnly=maybe", "?activeOnly=",
        "?limit=0", "?limit=2&count=3", "?offset=-1");
    for (String auth : Arrays.asList(null, ownerAuth)) {
      for (String query : malformed) {
        var refused = expand(closed.getId(), query, auth);
        assertEquals(401, refused.statusCode(), query + ": " + refused.body());
        assertEquals("no-store", refused.headers().firstValue("Cache-Control").orElse(""), query);
      }
    }
    for (String query : malformed) {
      var refused = expand(open.getId(), query, null);
      assertEquals(400, refused.statusCode(), query + ": " + refused.body());
      assertEquals("no-store", refused.headers().firstValue("Cache-Control").orElse(""), query);
      assertEquals(CedarErrorKey.INVALID_INPUT.getValue(),
          JsonMapper.STRICT_MAPPER.readTree(refused.body()).path("errorKey").asText(), refused.body());
    }
    // The refusal is the parameter's own, not one that reading the document would give. The stub's GETs are not
    // counted: indexing reads a new value constraint's document in the background, at any moment.
    var flag = expand(open.getId(), "?activeOnly=maybe", null);
    assertTrue(flag.body().contains("must be true or false"), flag.body());
    var number = expand(open.getId(), "?limit=abc", null);
    assertTrue(number.body().contains("must be an integer"), number.body());
  }

  private static HttpResponse<String> expand(String id, String query, String auth) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + SERVER.getLocalPort()
        + "/open/value-constraints/" + URLEncoder.encode(id, StandardCharsets.UTF_8) + "/expand" + query))
        .timeout(Duration.ofSeconds(30));
    if (auth != null) request.header("Authorization", auth);
    return CLIENT.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  /** The GETs the stub artifact server received that identify the given artifact, in arrival order. */
  private static List<Upstream> upstreamFor(String id) {
    String bare = id.substring(id.lastIndexOf('/') + 1);
    return upstream.stream().filter(request -> request.path().contains(bare)).toList();
  }

  private static Upstream lastFor(String id) {
    List<Upstream> requests = upstreamFor(id);
    assertFalse(requests.isEmpty(), "The artifact server received no request for " + id);
    return requests.get(requests.size() - 1);
  }

  private static Set<String> fieldNames(JsonNode node) {
    Set<String> names = new HashSet<>();
    node.fieldNames().forEachRemaining(names::add);
    return names;
  }

  private static HttpResponse<String> getFolder(String id, String auth, String query) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + SERVER.getLocalPort()
        + "/open/folders/" + URLEncoder.encode(id, StandardCharsets.UTF_8) + query))
        .timeout(Duration.ofSeconds(30));
    if (auth != null) request.header("Authorization", auth);
    return CLIENT.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static FolderServerFolder folder(CedarFolderId parent) {
    var folder = new FolderServerFolder();
    // This fixture moves between parents; keep its name distinct from the destination's children.
    folder.setName("Open test folder " + UUID.randomUUID());
    return folders.createFolderAsChildOfId(folder, parent,
        config.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class));
  }

  private static FolderServerArtifact create(CedarResourceType type, CedarFolderId parent) {
    FolderServerArtifact value = switch (type) {
      case TEMPLATE -> new FolderServerTemplate();
      case ELEMENT -> new FolderServerElement();
      case FIELD -> new FolderServerField();
      case VALUE_CONSTRAINT -> new FolderServerValueConstraint();
      case INSTANCE -> new FolderServerInstance();
      default -> throw new IllegalArgumentException();
    };
    value.setId(config.getLinkedDataUtil().buildNewLinkedDataId(type));
    value.setName("Open fixture");
    value.setDescription("Open fixture");
    if (value instanceof FolderServerSchemaArtifact schema) {
      schema.setVersion("1.0.0");
      schema.setPublicationStatus("bibo:draft");
      schema.setLatestVersion(true);
      schema.setLatestDraftVersion(true);
      schema.setLatestPublishedVersion(false);
    }
    assertNotNull(folders.createResourceAsChildOfId(value, parent));
    return value;
  }

  private static HttpResponse<String> get(CedarResourceType type, String id, String auth) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + SERVER.getLocalPort()
        + "/open/" + type.getPrefix() + "/" + URLEncoder.encode(id, StandardCharsets.UTF_8)))
        .timeout(Duration.ofSeconds(30));
    if (auth != null) request.header("Authorization", auth);
    return CLIENT.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
  }
}
