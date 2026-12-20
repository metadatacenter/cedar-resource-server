package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.cedar.resource.deletion.ArtifactDeletionCompletionService;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarTemplateInstanceId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.server.security.model.user.CedarUser;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies permission-scoped visibility of blocking outside instances in both recursive folder
 * deletion plans and GET /templates/{id}/references against a real embedded Neo4j graph.
 */
@Tag("integration")
class OutsideInstanceVisibilityTest {
  private static final Map<String, List<String>> templateReferences = new ConcurrentHashMap<>();
  private static final Map<String, ObjectNode> documents = new ConcurrentHashMap<>();
  private static HttpServer artifactServer;
  private static ExecutorService artifactThreads;
  private static CedarConfig config;
  private static CedarUser user1;
  private static CedarUser user2;
  private static String auth1;
  private static String auth2;
  private static FolderServiceSession folders1;
  private static FolderServiceSession folders2;
  private static CedarFolderId home1;
  private static CedarFolderId home2;
  private static ArtifactDeletionCompletionService completion;
  private static final HttpClient client = HttpClient.newHttpClient();
  private static final DropwizardTestSupport<ResourceServerConfiguration> server =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  @BeforeAll
  static void start() throws Exception {
    artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    artifactThreads = Executors.newCachedThreadPool();
    artifactServer.setExecutor(artifactThreads);
    artifactServer.createContext("/", OutsideInstanceVisibilityTest::handleArtifact);
    artifactServer.start();
    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0", "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1", "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
        "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifactServer.getAddress().getPort()),
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1", "CEDAR_OPENSEARCH_REST_PORT", "1"));
    server.before();
    config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(config);
    EmbeddedCedarNeo4j.seed(config);
    user1 = TestAuthUtil.getTestUser1(config);
    user2 = TestAuthUtil.getTestUser2(config);
    auth1 = TestAuthUtil.getTestUser1AuthHeader(config);
    auth2 = TestAuthUtil.getTestUser2AuthHeader(config);
    folders1 = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(user1));
    folders2 = CedarDataServices.getInstance().getFolderServiceSession(CedarRequestContextFactory.fromUser(user2));
    home1 = folders1.findHomeFolderOf().getResourceId();
    home2 = folders2.findHomeFolderOf().getResourceId();
    completion = new ArtifactDeletionCompletionService(config,
        CedarDataServices.getInstance().getNeoUserService(), new NoOpNodeIndexingService(config));
    AbstractResourceServerResource.injectArtifactDeletionCompletionService(completion);
    AbstractResourceServerResource.injectServices(new NoOpNodeIndexingService(config),
        new IndexUtils(config).getNodeSearchingService(), ClassScopedSearchPermissionServices.open(config));
  }

  @AfterAll
  static void stop() {
    completion.close();
    server.after();
    artifactServer.stop(0);
    artifactThreads.shutdownNow();
  }

  private static void handleArtifact(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    String method = exchange.getRequestMethod();
    if ("POST".equals(method) && "/templates/deletion-references".equals(path)) {
      JsonNode requested = JsonMapper.STRICT_MAPPER.readTree(exchange.getRequestBody());
      ObjectNode result = JsonMapper.STRICT_MAPPER.createObjectNode();
      for (JsonNode entry : requested) {
        String id = resolveId(entry.asText());
        ArrayNode arr = result.putArray(id);
        for (String ref : templateReferences.getOrDefault(id, List.of())) {
          arr.add(ref);
        }
      }
      sendJson(exchange, 200, result, null);
      return;
    }
    if ("GET".equals(method)) {
      String id = resolveId(path.startsWith("/") ? path.substring(1) : path);
      ObjectNode doc = documents.get(id);
      if (doc != null) {
        sendJson(exchange, 200, doc, "\"1\"");
        return;
      }
    }
    exchange.sendResponseHeaders(404, -1);
    exchange.close();
  }

  private static String resolveId(String idOrPath) {
    if (idOrPath.startsWith("http://") || idOrPath.startsWith("https://")) return idOrPath;
    if (idOrPath.startsWith("templates/")) {
      return config.getLinkedDataUtil().resolveResourceId(CedarResourceType.TEMPLATE, idOrPath);
    }
    if (idOrPath.startsWith("template-instances/")) {
      return config.getLinkedDataUtil().resolveResourceId(CedarResourceType.INSTANCE, idOrPath);
    }
    return config.getLinkedDataUtil().resolveResourceId(CedarResourceType.TEMPLATE, idOrPath);
  }

  private static void sendJson(HttpExchange exchange, int status, JsonNode body, String etag) throws IOException {
    byte[] bytes = JsonMapper.STRICT_MAPPER.writeValueAsBytes(body);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    if (etag != null) exchange.getResponseHeaders().set("ETag", etag);
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private static CedarFolderId createFolder(FolderServiceSession session, String name, CedarFolderId parent) {
    var folder = new FolderServerFolder();
    folder.setName(name);
    var id = CedarFolderId.build(config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FOLDER));
    return session.createFolderAsChildOfId(folder, parent, id).getResourceId();
  }

  private static String createTemplate(FolderServiceSession session, String name, CedarFolderId parent) {
    String id = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    var tpl = new FolderServerTemplate();
    tpl.setId(id);
    tpl.setName(name);
    tpl.setVersion("0.0.1");
    tpl.setPublicationStatus("bibo:draft");
    assertNotNull(session.createResourceAsChildOfId(tpl, parent));
    documents.put(id, JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id));
    return id;
  }

  private static String createInstance(FolderServiceSession session, String name, String templateId, CedarFolderId parent) {
    String id = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE);
    var inst = new FolderServerInstance();
    inst.setId(id);
    inst.setName(name);
    inst.setIsBasedOn(CedarTemplateId.build(templateId));
    assertNotNull(session.createResourceAsChildOfId(inst, parent));
    documents.put(id, JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id));
    return id;
  }

  private static void grantViewer(CedarUser owner, String resourceId, CedarUser recipient) throws Exception {
    var req = new ResourcePermissionsRequest();
    req.setOwner(new ResourcePermissionUser(owner.getId()));
    req.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(recipient.getId()), ResourceRole.VIEWER));
    var id = CedarTemplateInstanceId.build(resourceId);
    assertFalse(CedarDataServices.getInstance()
        .getResourcePermissionServiceSession(CedarRequestContextFactory.fromUser(owner))
        .updateResourcePermissions(id, req).isError());
  }

  private static HttpResponse<String> get(String path, String auth) throws Exception {
    var builder = HttpRequest.newBuilder()
        .uri(URI.create("http://127.0.0.1:" + server.getLocalPort() + path))
        .timeout(Duration.ofSeconds(10))
        .header("Accept", "application/json");
    if (auth != null) builder.header("Authorization", auth);
    return client.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void separatesAccessibleAndRestrictedOutsideInstancesWithoutLeakingPrivateLocations() throws Exception {
    CedarFolderId targetFolder = createFolder(folders1, "Target " + UUID.randomUUID(), home1);
    CedarFolderId ownOtherFolder = createFolder(folders1, "Own Outside Folder " + UUID.randomUUID(), home1);
    CedarFolderId privateFolder2 = createFolder(folders2, "Secret User2 Folder " + UUID.randomUUID(), home2);

    String templateId = createTemplate(folders1, "Shared Journey Template", targetFolder);
    String ownOutside = createInstance(folders1, "Own Metadata", templateId, ownOtherFolder);
    String privateOutside = createInstance(folders2, "Private User2 Metadata", templateId, privateFolder2);
    String sharedOutside = createInstance(folders2, "Shared Metadata In Secret Folder", templateId, privateFolder2);
    grantViewer(user2, sharedOutside, user1);

    templateReferences.put(templateId, List.of(ownOutside, privateOutside, sharedOutside));

    // 1. Recursive folder deletion plan as user1
    String encodedFolder = URLEncoder.encode(targetFolder.getId(), StandardCharsets.UTF_8);
    HttpResponse<String> planResponse = get("/folders/" + encodedFolder + "/deletion", auth1);
    assertEquals(200, planResponse.statusCode(), planResponse.body());
    JsonNode plan = JsonMapper.STRICT_MAPPER.readTree(planResponse.body());
    assertFalse(plan.path("allowed").asBoolean());
    assertEquals(3, plan.path("instancesOutside").asLong());
    assertEquals(1, plan.path("instancesOutsideRestricted").asLong());
    // Never leak user2's private instance or private folder
    assertFalse(planResponse.body().contains(privateOutside));
    assertFalse(planResponse.body().contains("Private User2 Metadata"));
    assertFalse(planResponse.body().contains("Secret User2 Folder"));

    JsonNode tplItem = null;
    for (JsonNode item : plan.path("items")) {
      if (templateId.equals(item.path("id").asText())) tplItem = item;
    }
    assertNotNull(tplItem, planResponse.body());
    assertEquals(3, tplItem.path("instancesOutside").asLong());
    assertEquals(1, tplItem.path("instancesOutsideRestricted").asLong());
    JsonNode accessible = tplItem.path("accessibleOutsideInstances");
    assertEquals(2, accessible.size());
    assertEquals(ownOutside, accessible.get(0).path("id").asText());
    assertEquals("Own Metadata", accessible.get(0).path("name").asText());
    assertEquals(ownOtherFolder.getId(), accessible.get(0).path("parentId").asText());
    assertTrue(accessible.get(0).path("parentName").asText().startsWith("Own Outside Folder "));
    // Shared instance is readable, but its parent folder is NOT readable -> parentId & parentName must be null
    assertEquals(sharedOutside, accessible.get(1).path("id").asText());
    assertEquals("Shared Metadata In Secret Folder", accessible.get(1).path("name").asText());
    assertTrue(accessible.get(1).path("parentId").isNull());
    assertTrue(accessible.get(1).path("parentName").isNull());

    // 2. GET /templates/{id}/references as user1
    String encodedTemplate = URLEncoder.encode(templateId, StandardCharsets.UTF_8);
    HttpResponse<String> refResponse = get("/templates/" + encodedTemplate + "/references", auth1);
    assertEquals(200, refResponse.statusCode(), refResponse.body());
    JsonNode refs = JsonMapper.STRICT_MAPPER.readTree(refResponse.body());
    assertEquals(3, refs.path("totalCount").asLong());
    assertEquals(1, refs.path("restrictedCount").asLong());
    assertEquals(2, refs.path("instances").size());
    assertEquals(ownOutside, refs.path("instances").get(0).path("id").asText());
    assertEquals(ownOtherFolder.getId(), refs.path("instances").get(0).path("parentId").asText());
    assertEquals(sharedOutside, refs.path("instances").get(1).path("id").asText());
    assertTrue(refs.path("instances").get(1).path("parentId").isNull());
    assertFalse(refResponse.body().contains(privateOutside));
    assertFalse(refResponse.body().contains("Secret User2 Folder"));

    // 3. Unauthorized callers cannot read /templates/{id}/references
    assertEquals(401, get("/templates/" + encodedTemplate + "/references", null).statusCode());
    assertEquals(403, get("/templates/" + encodedTemplate + "/references", auth2).statusCode());
  }
}
