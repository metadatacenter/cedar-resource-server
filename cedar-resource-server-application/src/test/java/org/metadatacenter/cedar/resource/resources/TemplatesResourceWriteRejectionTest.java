package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;
import org.metadatacenter.util.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Endpoint tests for write-path failures, including the compact YAML convenience and an unavailable
 * artifact server. The graph is embedded and the downstream server is deliberately on a dead port,
 * so these tests run against the booted application with no live backend.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("integration")
public class TemplatesResourceWriteRejectionTest {

  static {
    // Must run before the test support boots the server. OS-assigned ports, so the test
    // instance never collides with a running dev server; Redis on a dead port, since queue
    // writes are best-effort.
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

  private static String authHeaderUser1;
  private static String authHeaderAdmin;
  private static String authHeaderUser2;
  private static CedarConfig cedarConfig;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE);
    cedarConfig = CedarConfig.getInstance(environment);
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    authHeaderUser1 = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    authHeaderAdmin = TestAuthUtil.getAdminUserAuthHeader(cedarConfig);
    authHeaderUser2 = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
  }

  private HttpResponse<String> post(String query, String body, String contentType) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/templates" + query))
        .header("Authorization", authHeaderUser1)
        .header("Content-Type", contentType)
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> search(String query) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/search" + query))
        .timeout(Duration.ofSeconds(5))
        .header("Authorization", authHeaderUser1)
        .GET()
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> searchDeep(String query) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/search-deep" + query))
        .timeout(Duration.ofSeconds(5))
        .header("Authorization", authHeaderUser1)
        .GET()
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> postCommand(String command, String body) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/" + command))
        .header("Authorization", authHeaderUser1)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> putTemplate(String id, String query, String body, String contentType,
                                           String authHeader) throws Exception {
    return putTemplate(id, query, body, contentType, authHeader, null);
  }

  private HttpResponse<String> putTemplate(String id, String query, String body, String contentType,
                                           String authHeader, String ifMatch) throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/templates/"
            + URLEncoder.encode(id, StandardCharsets.UTF_8) + query))
        .header("Authorization", authHeader)
        .header("Content-Type", contentType);
    if (ifMatch != null) {
      request.header("If-Match", ifMatch);
    }
    return CLIENT.send(request.PUT(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  public void compactParameterIsRejectedOnWrite() throws Exception {
    HttpResponse<String> response = post("?compact=true", "type: template\nname: X\n", "application/yaml");
    Assertions.assertEquals(400, response.statusCode());
    Assertions.assertTrue(response.body().contains("not supported on write operations"));
  }

  @Test
  public void compactParameterIsRejectedOnWriteEvenWhenFalse() throws Exception {
    HttpResponse<String> response = post("?compact=false", "type: template\nname: X\n", "application/yaml");
    Assertions.assertEquals(400, response.statusCode());
  }

  @Test
  public void compactYamlBodyIsRejected() throws Exception {
    String compact = "type: template\n"
        + "name: Study\n"
        + "id: https://repo.metadatacenter.org/templates/7b8977ed-c4d7-4c29-b202-53e38a41c723\n"
        + "children:\n"
        + "- key: study-name\n"
        + "  type: text-field\n"
        + "  name: Study Name\n";
    HttpResponse<String> response = post("", compact, "application/yaml");
    Assertions.assertEquals(400, response.statusCode());
    Assertions.assertTrue(response.body().contains("compact form"));
  }

  @Test
  public void verbatimYamlBodyIsRejectedBeforeItCanBeTranscoded() throws Exception {
    String id = "https://repo.metadatacenter.org/templates/7b8977ed-c4d7-4c29-b202-53e38a41c723";
    HttpResponse<String> response = putTemplate(id, "?verbatim=true", "type: template\nname: X\n",
        "application/yaml", authHeaderAdmin);

    Assertions.assertEquals(400, response.statusCode());
    Assertions.assertTrue(response.body().contains("verbatimWriteRefused"));
    Assertions.assertTrue(response.body().contains("needs a JSON body"));
  }

  @Test
  public void templateUpdatePermissionAloneCannotCreateByPut() throws Exception {
    // Change the user where requests read it, through the service, not on a fixture object the service
    // may only have copied.
    var users = TestAuthUtil.getInMemoryUserService(cedarConfig);
    CedarUser original = users.findUser(TestAuthUtil.getTestUser2(cedarConfig).getResourceId());
    var originalRoles = List.copyOf(original.getRoles());
    List<String> originalPermissions = List.copyOf(original.getPermissions());
    users.replaceRolesAndPermissions(original.getResourceId(), originalRoles,
        List.of(CedarPermission.LOGGED_IN.getPermissionName(), CedarPermission.TEMPLATE_UPDATE.getPermissionName()));
    try {
      String absentId = "https://repo.metadatacenter.org/templates/7b8977ed-c4d7-4c29-b202-53e38a41c724";
      HttpResponse<String> response = putTemplate(absentId, "", "{}", "application/json",
          authHeaderUser2);
      Assertions.assertEquals(403, response.statusCode());
    } finally {
      users.replaceRolesAndPermissions(original.getResourceId(), originalRoles, originalPermissions);
    }
  }

  @Test
  public void conditionalPutCannotCreateAnAbsentGraphArtifact() throws Exception {
    String absentId = "https://repo.metadatacenter.org/templates/7b8977ed-c4d7-4c29-b202-53e38a41c725";
    for (String ifMatch : List.of("\"9\"", "*")) {
      HttpResponse<String> response = putTemplate(absentId, "", "{}", "application/json",
          authHeaderUser1, ifMatch);
      Assertions.assertEquals(412, response.statusCode(), response.body());
    }
  }

  /**
   * A create by PUT repeated after its answer was lost finds its identity taken in the graph and answers
   * 428 before it writes. The artifact server is unreachable in this class, so had the repeat tried to
   * write again it would have answered 503.
   */
  @Test
  public void aRepeatedCreateByPutAnswers428BeforeItWrites() throws Exception {
    CedarRequestContext user1Context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1Context);
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName("Created at a chosen identifier by TemplatesResourceWriteRejectionTest");
    template.setDescription("The first attempt of a create whose answer was lost");
    template.setVersion("0.0.1");
    template.setPublicationStatus(BiboStatus.DRAFT.getValue());
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    FolderServerArtifact created = folders.createResourceAsChildOfId(template, folders.findHomeFolderOf().getResourceId());
    Assertions.assertNotNull(created);
    String body = "{\"@id\":\"" + created.getId() + "\",\"schema:name\":\"Created at a chosen identifier\"}";

    HttpResponse<String> response = putTemplate(created.getId(), "", body, "application/json", authHeaderUser1);

    Assertions.assertEquals(428, response.statusCode(), response.body());
    Assertions.assertTrue(response.body().contains("artifactPreconditionRequired"), response.body());
  }

  /**
   * An identifier the request supplies that cannot be resolved is refused in the shared error body,
   * with a message saying what was wrong. The refusal had no entity, so it reached the client as a 400
   * whose body carried no message.
   */
  @Test
  public void anUnresolvableIdentifierIsRefusedWithItsMessage() throws Exception {
    assertIdentifierRefusal(putTemplate("not-a-uuid", "", "{}", "application/json", authHeaderUser1),
        "Invalid template identifier");
    assertIdentifierRefusal(search("?is_based_on=%20"), "A resource identifier is required");
    assertIdentifierRefusal(search("?id=users%2F11111111-2222-3333-4444-555555555555"),
        "Expected a folder or artifact type");
  }

  /**
   * A continuation says where a walk carries on, and an offset says how far in a page starts, so a request
   * holding both asks for two different pages. It is refused before anything is read: a refusal that came
   * later would meet the dead index port of this class and answer 503, or the graph and answer a page.
   */
  @Test
  public void aContinuationWithAnOffsetIsRefused() throws Exception {
    for (String query : List.of("?q=kidney&continuation=start&offset=1",
        "?q=kidney&continuation=resume-token&offset=0",
        "?mode=special-folders&continuation=start&offset=1")) {
      HttpResponse<String> response = searchDeep(query);
      Assertions.assertEquals(400, response.statusCode(), query + ": " + response.body());
      JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
      Assertions.assertEquals("BAD_REQUEST", error.path("status").asText(), response.body());
      Assertions.assertEquals("Pass a continuation or an offset, not both!", error.path("message").asText(),
          response.body());
    }
  }

  /**
   * A search by template returns instances of that template, so selectors and filters incompatible with instances
   * are refused before reaching OpenSearch.
   */
  @Test
  public void aSearchByTemplateRefusesIncompatibleSelectors() throws Exception {
    String base = "?is_based_on=templates%2F00000000-0000-0000-0000-000000000000";
    for (String extra : List.of("&version=latest", "&publication_status=bibo:draft", "&resource_types=template",
        "&mode=special-folders")) {
      String query = base + extra;
      for (HttpResponse<String> response : List.of(search(query), searchDeep(query))) {
        Assertions.assertEquals(400, response.statusCode(), query + ": " + response.body());
        JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
        Assertions.assertEquals("BAD_REQUEST", error.path("status").asText(), response.body());
      }
    }
  }

  private static void assertIdentifierRefusal(HttpResponse<String> response, String message) throws Exception {
    Assertions.assertEquals(400, response.statusCode(), response.body());
    JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("BAD_REQUEST", error.path("status").asText(), response.body());
    Assertions.assertEquals(400, error.path("statusCode").asInt(), response.body());
    Assertions.assertEquals("invalidInput", error.path("errorKey").asText(), response.body());
    Assertions.assertEquals(message, error.path("message").asText(), response.body());
  }

  @Test
  public void unavailableArtifactServerReturnsSanitizedServiceUnavailable() throws Exception {
    HttpResponse<String> response = post("", "{}", "application/json");

    Assertions.assertEquals(503, response.statusCode(), response.body());
    JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText(), response.body());
    Assertions.assertEquals("Downstream service is unavailable", error.path("message").asText(), response.body());
    Assertions.assertTrue(error.path("originalException").isMissingNode()
        || error.path("originalException").isNull(), response.body());
    Assertions.assertTrue(error.path("sourceException").isMissingNode()
        || error.path("sourceException").isNull(), response.body());
    Assertions.assertFalse(response.body().contains("127.0.0.1"), response.body());
  }

  @Test
  public void unavailableArtifactServerRemainsServiceUnavailableThroughValidationCommand() throws Exception {
    HttpResponse<String> response = postCommand("artifact-validations/template", "{}");

    Assertions.assertEquals(503, response.statusCode(), response.body());
    JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText(), response.body());
    Assertions.assertEquals("Downstream service is unavailable", error.path("message").asText(), response.body());
  }

  @Test
  public void unavailableTemplateLookupRemainsServiceUnavailableForYamlInstances() throws Exception {
    String templateId = draftTemplateId();
    String body = "type: instance\n"
        + "name: Outage fixture\n"
        + "isBasedOn: " + templateId + "\n";
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/template-instances"))
        .header("Authorization", authHeaderUser1)
        .header("Content-Type", "application/yaml")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();

    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    Assertions.assertEquals(503, response.statusCode(), response.body());
    JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText(), response.body());
    Assertions.assertEquals("Downstream service is unavailable", error.path("message").asText(), response.body());
  }

  @Test
  public void instanceCreateAndValidationRefuseUnreadableBasedOnTemplateBeforeReachingArtifactServer() throws Exception {
    String privateTemplateId = draftTemplateId();
    String jsonInstance = JsonMapper.STRICT_MAPPER.createObjectNode()
        .put("schema:isBasedOn", privateTemplateId)
        .put("schema:name", "Cross-tenant instance probe")
        .toString();
    String yamlInstance = "type: instance\nname: Cross-tenant YAML probe\nisBasedOn: " + privateTemplateId + "\n";
    String compositeWithoutSchema = "{\"instance\":{\"@context\":{},\"schema:isBasedOn\":\"" + privateTemplateId + "\"}}";
    String compositeWithSchema = "{\"schema\":{},\"instance\":{\"@context\":{},\"schema:isBasedOn\":\"" + privateTemplateId + "\"}}";

    // POST /template-instances (JSON and YAML) must refuse with 403 before touching artifact-server.
    for (String[] entry : new String[][] {
        {"/template-instances", "application/json", jsonInstance},
        {"/template-instances", "application/yaml", yamlInstance},
        {"/artifact-validations/instance", "application/json", jsonInstance},
        {"/artifact-validations/instance", "application/yaml", yamlInstance},
        {"/artifact-validations/instance", "application/json", compositeWithoutSchema},
    }) {
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + entry[0]))
          .header("Authorization", authHeaderUser2)
          .header("Content-Type", entry[1])
          .POST(HttpRequest.BodyPublishers.ofString(entry[2]))
          .build();
      HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
      Assertions.assertEquals(403, response.statusCode(),
          entry[0] + " (" + entry[1] + ") must refuse unreadable schema:isBasedOn: " + response.body());
      Assertions.assertTrue(response.body().contains("noReadAccessToArtifact"), response.body());
    }

    // PUT /template-instances/{newId} (JSON and YAML) must also refuse with 403 before touching artifact-server.
    String newInstanceId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE);
    String putPath = "/template-instances/" + URLEncoder.encode(newInstanceId, StandardCharsets.UTF_8);
    for (String[] entry : new String[][] {
        {"application/json", jsonInstance},
        {"application/yaml", yamlInstance},
    }) {
      HttpRequest request = HttpRequest.newBuilder()
          .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + putPath))
          .header("Authorization", authHeaderUser2)
          .header("Content-Type", entry[0])
          .PUT(HttpRequest.BodyPublishers.ofString(entry[1]))
          .build();
      HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
      Assertions.assertEquals(403, response.statusCode(),
          "PUT " + putPath + " (" + entry[0] + ") must refuse unreadable schema:isBasedOn: " + response.body());
      Assertions.assertTrue(response.body().contains("noReadAccessToArtifact"), response.body());
    }

    // Composite validation with an inline schema reads no stored template, so it reaches the (unavailable) artifact server.
    HttpRequest inlineSchemaReq = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/artifact-validations/instance"))
        .header("Authorization", authHeaderUser2)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(compositeWithSchema))
        .build();
    HttpResponse<String> inlineResp = CLIENT.send(inlineSchemaReq, HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(503, inlineResp.statusCode(), inlineResp.body());
  }

  /** The vocabulary list refuses a limit it does not serve before it reads the index, and reports an index it cannot reach. */
  @Test
  public void vocabularyListRefusesALimitOutsideItsRangeAndReportsAnUnavailableIndex() throws Exception {
    for (String limit : List.of("0", "-1", "101")) {
      HttpResponse<String> refusal = search("/term-sources?limit=" + limit);
      Assertions.assertEquals(400, refusal.statusCode(), refusal.body());
      Assertions.assertTrue(refusal.body().contains("limit must be between 1 and 100."), refusal.body());
    }
    HttpResponse<String> outage = search("/term-sources?q=loinc&limit=100");
    Assertions.assertEquals(503, outage.statusCode(), outage.body());
    Assertions.assertEquals("OpenSearch is unavailable",
        JsonMapper.STRICT_MAPPER.readTree(outage.body()).path("message").asText(), outage.body());

    HttpResponse<String> anonymous = CLIENT.send(HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/search/term-sources")).GET().build(),
        HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(401, anonymous.statusCode(), anonymous.body());
  }

  @Test
  public void unavailableOpenSearchReturnsSanitizedServiceUnavailable() throws Exception {
    HttpResponse<String> response = search("?q=outage");

    Assertions.assertEquals(503, response.statusCode(), response.body());
    JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText(), response.body());
    Assertions.assertEquals("OpenSearch is unavailable", error.path("message").asText(), response.body());
    Assertions.assertTrue(error.path("originalException").isMissingNode()
        || error.path("originalException").isNull(), response.body());
    Assertions.assertTrue(error.path("sourceException").isMissingNode()
        || error.path("sourceException").isNull(), response.body());
    Assertions.assertFalse(response.body().contains("127.0.0.1"), response.body());
  }

  /**
   * A published template in the graph, so the publication guard has something real to refuse. The
   * artifact server is on a dead port throughout this class, so a write that gets past the guard
   * fails downstream instead: that difference is exactly what these tests read.
   */
  private String publishedTemplateId() throws Exception {
    CedarRequestContext user1Context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1Context);
    CedarFolderId home = folders.findHomeFolderOf().getResourceId();
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName("Published by TemplatesResourceWriteRejectionTest");
    template.setDescription("Published, so it may not be edited");
    template.setVersion("1.0.0");
    template.setPublicationStatus(BiboStatus.PUBLISHED.getValue());
    template.setLatestVersion(true);
    template.setLatestPublishedVersion(true);
    FolderServerArtifact created = folders.createResourceAsChildOfId(template, home);
    Assertions.assertNotNull(created, "the published template should be created");
    return created.getId();
  }

  @Test
  public void publishedTemplateRefusesAnOrdinaryUpdate() throws Exception {
    // If-Match is required of any update and is checked first, so the conditional header has to be
    // satisfied before the publication guard is what answers.
    HttpResponse<String> response = putTemplate(publishedTemplateId(), "", "{}", "application/json",
        authHeaderAdmin, "*");

    Assertions.assertEquals(400, response.statusCode(), response.body());
    Assertions.assertTrue(response.body().contains("publishedArtifactCanNotBeChanged"), response.body());
  }

  @Test
  public void publishedTemplateAcceptsAVerbatimWrite() throws Exception {
    // Publication stops editing, not stating the document in full. The write proceeds to the artifact
    // server, which is unreachable here, so the proof is that the publication guard is no longer what
    // stops it.
    HttpResponse<String> response = putTemplate(publishedTemplateId(), "?verbatim=true", "{}",
        "application/json", authHeaderAdmin, "*");

    Assertions.assertFalse(response.body().contains("publishedArtifactCanNotBeChanged"), response.body());
    Assertions.assertEquals(503, response.statusCode(), response.body());
  }

  /**
   * Version, publication status and predecessor change only through the lifecycle commands, which keep
   * both stores and the version chain in step. An ordinary update that states any of the three otherwise
   * than the graph holds it is refused before the artifact server is asked. One that states all three as
   * they are gets past the check and fails on the unreachable artifact server.
   */
  @Test
  public void anOrdinaryUpdateCannotChangeWhatTheLifecycleCommandsMaintain() throws Exception {
    String id = draftTemplateId();
    ObjectNode unchanged = JsonMapper.STRICT_MAPPER.createObjectNode()
        .put("@id", id)
        .put("pav:version", "1.0.0")
        .put("bibo:status", BiboStatus.DRAFT.getValue());
    ObjectNode withoutAVersion = unchanged.deepCopy();
    withoutAVersion.remove("pav:version");
    List<ObjectNode> lifecycleChanges = List.of(
        unchanged.deepCopy().put("pav:version", "2.0.0"),
        withoutAVersion,
        unchanged.deepCopy().put("bibo:status", BiboStatus.PUBLISHED.getValue()),
        unchanged.deepCopy().put("pav:previousVersion",
            cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE)));

    for (ObjectNode body : lifecycleChanges) {
      HttpResponse<String> response = putTemplate(id, "", body.toString(), "application/json", authHeaderUser1, "*");

      Assertions.assertEquals(400, response.statusCode(), body + ": " + response.body());
      Assertions.assertEquals("invalidData",
          JsonMapper.STRICT_MAPPER.readTree(response.body()).path("errorKey").asText(), response.body());
    }
    HttpResponse<String> response = putTemplate(id, "", unchanged.toString(), "application/json", authHeaderUser1, "*");
    Assertions.assertEquals(503, response.statusCode(), response.body());
  }

  /** A draft template at 1.0.0 in the test user's home folder, with no predecessor. */
  private String draftTemplateId() throws Exception {
    CedarRequestContext user1Context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(user1Context);
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName("Draft by TemplatesResourceWriteRejectionTest");
    template.setVersion("1.0.0");
    template.setPublicationStatus(BiboStatus.DRAFT.getValue());
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    template.setLatestPublishedVersion(false);
    FolderServerArtifact created = folders.createResourceAsChildOfId(template, folders.findHomeFolderOf().getResourceId());
    Assertions.assertNotNull(created, "the draft template should be created");
    return created.getId();
  }

  @Test
  public void publishedTemplateStillRefusesAVerbatimWriteWithoutThePermission() throws Exception {
    // The verbatim permission is the whole gate, so a caller without it must not reach the artifact.
    HttpResponse<String> response = putTemplate(publishedTemplateId(), "?verbatim=true", "{}",
        "application/json", authHeaderUser1);

    Assertions.assertEquals(403, response.statusCode(), response.body());
    Assertions.assertTrue(response.body().contains("permissionMissing"), response.body());
  }

  @Test
  @Order(Integer.MAX_VALUE)
  public void unavailableGraphReturnsSanitizedServiceUnavailable() throws Exception {
    // This destructive probe must be last in the class. The shared helper resets itself so the
    // next booted test class starts and seeds a fresh harness rather than inheriting this outage.
    EmbeddedCedarNeo4j.stopAndReset();

    HttpResponse<String> response = search("?mode=special-folders");

    Assertions.assertEquals(503, response.statusCode(), response.body());
    JsonNode error = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals("SERVICE_UNAVAILABLE", error.path("status").asText(), response.body());
    Assertions.assertEquals("Neo4j is unavailable", error.path("message").asText(), response.body());
    Assertions.assertTrue(error.path("originalException").isMissingNode()
        || error.path("originalException").isNull(), response.body());
    Assertions.assertTrue(error.path("sourceException").isMissingNode()
        || error.path("sourceException").isNull(), response.body());
    Assertions.assertFalse(response.body().contains("127.0.0.1"), response.body());
  }

}
