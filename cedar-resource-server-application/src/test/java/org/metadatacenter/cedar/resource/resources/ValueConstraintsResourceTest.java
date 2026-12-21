package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.cedar.resource.version.VersionProjectionService;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.constant.CedarHeaderParameters;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.OpenApiResponseContract;
import org.metadatacenter.util.test.TestAuthUtil;
import org.metadatacenter.util.test.TestHttpClient;

import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The value-constraint routes over HTTP, with the workspace graph embedded and the artifact server
 * replaced by a stub that keeps value constraints the way the artifact server does: POST mints a draft,
 * PUT creates or replaces under If-Match, and every answer carries the document's revision as its ETag.
 *
 * <p>Each refusal is checked for what it leaves behind as well as for its status. The stub records every
 * write it receives, so a refused request is shown to have written nothing, and the stored document is
 * read again to show it is unchanged.
 *
 * <p>The definition-writes switch is the deployment's, and it is off. The cases that need it on set the
 * resource's test override, and the override is cleared after every case.
 */
@Tag("integration")
public class ValueConstraintsResourceTest {

  private static final String COLLECTION = "/value-constraints/";
  private static final String JSON_LD_TYPE = "https://schema.metadatacenter.org/core/ValueConstraint";

  private static final Map<String, ObjectNode> STORED = new ConcurrentHashMap<>();
  private static final Map<String, List<String>> REFERENCES = new ConcurrentHashMap<>();
  private static final Map<String, Integer> REVISION_OF = new ConcurrentHashMap<>();
  private static final AtomicInteger REVISIONS = new AtomicInteger();
  private static final Set<String> REQUEST_IDS = ConcurrentHashMap.newKeySet();
  /** Every definition write and every other write caused by this suite, as "METHOD identifier" or "METHOD collection". */
  private static final List<String> WRITES = new CopyOnWriteArrayList<>();
  /** Every revision the stub was asked for as an exact publication, by identifier. */
  private static final List<String> EXACT_READS = new CopyOnWriteArrayList<>();
  /** Every body the stub was asked to validate. */
  private static final List<JsonNode> VALIDATIONS = new CopyOnWriteArrayList<>();
  /** Revisions another value constraint references, whose deletion the stub refuses as the artifact server does. */
  private static final Set<String> IN_USE = ConcurrentHashMap.newKeySet();
  /** The last body the stub received on a write. */
  private static volatile @Nullable JsonNode lastWrittenBody;
  /** The raw query of the last write the stub received, or null when it had none. */
  private static volatile @Nullable String lastWriteQuery;

  private static HttpServer artifactServer;

  static {
    try {
      artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException("Could not bind the stub artifact server", e);
    }
    artifactServer.createContext("/", ValueConstraintsResourceTest::handleArtifactRequest);
    artifactServer.start();

    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0",
        "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1",
        "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
        "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifactServer.getAddress().getPort()),
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1",
        "CEDAR_OPENSEARCH_REST_PORT", "1"));
  }

  private static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static CedarConfig cedarConfig;
  private static String ownerAuth;
  private static String strangerAuth;
  private static CedarFolderId homeFolderId;
  private static FolderServiceSession ownerFolderSession;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    ownerAuth = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    strangerAuth = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);

    // These tests make publication jobs due and advance recovery themselves. A scheduled pass
    // could claim the job before resume(), or consume the projection before we count it.
    Objects.requireNonNull(AbstractResourceServerResource.versionProjectionService).close();
    AbstractResourceServerResource.injectVersionProjectionService(new VersionProjectionService(
        cedarConfig, CedarDataServices.getInstance().getNeoUserService(), new NoOpNodeIndexingService(cedarConfig)));

    AbstractResourceServerResource.injectArtifactDeletionCompletionService(
        new org.metadatacenter.cedar.resource.deletion.ArtifactDeletionCompletionService(cedarConfig,
            org.metadatacenter.bridge.CedarDataServices.getInstance().getNeoUserService(),
            new NoOpNodeIndexingService(cedarConfig)));
    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        ClassScopedSearchPermissionServices.open(cedarConfig));

    CedarRequestContext ownerContext = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    ownerFolderSession = CedarDataServices.getInstance().getFolderServiceSession(ownerContext);
    homeFolderId = ownerFolderSession.findHomeFolderOf().getResourceId();
  }

  @AfterAll
  public static void oneTimeTearDown() {
    definitionWrites(true);
    Objects.requireNonNull(AbstractResourceServerResource.versionProjectionService).close();
    SERVER.after();
    artifactServer.stop(0);
  }

  @AfterEach
  public void restoreTheDeploymentSwitch() {
    definitionWrites(true);
    composition(true);
    REFERENCES.clear();
    IN_USE.clear();
  }

  // The embedded server shares one configuration for the life of the fork. Keep all switch
  // overrides in the test and restore the configured value between requests.
  private static void definitionWrites(boolean enabled) {
    var flags = cedarConfig.getValueConstraintFeatures();
    try {
      JsonMapper.MAPPER.updateValue(flags, Map.of("definitionWrites", enabled));
    } catch (IOException ex) {
      throw new AssertionError(ex);
    }
  }

  private static void composition(boolean enabled) {
    try {
      JsonMapper.MAPPER.updateValue(cedarConfig.getValueConstraintFeatures(), Map.of("composition", enabled));
    } catch (IOException ex) {
      throw new AssertionError(ex);
    }
  }

  // Writes are on by default; kill-switch still blocks writes cleanly

  @Test
  public void theDeploymentSwitchIsOnByDefault() {
    Assertions.assertTrue(cedarConfig.getValueConstraintFeatures().isDefinitionWrites(),
        "value-constraint definition writes are enabled by default");
  }

  @Test
  public void withWritesDisabledEveryDefinitionWriteIsRefusedAndNothingIsWritten() throws Exception {
    String id = createdValueConstraint("Disabled-switch fixture");
    definitionWrites(false);
    String before = storedState(id);
    int writes = WRITES.size();

    HttpResponse<String> post = send("POST", "/value-constraints", json(minimalJson("Refused")), ownerAuth, null, JSON, JSON);
    assertRefused(post, 403, "valueConstraintNotCreated");

    String fresh = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    HttpResponse<String> putCreate = send("PUT", path(fresh), json(minimalJson("Refused")), ownerAuth, null, JSON, JSON);
    assertRefused(putCreate, 403, "valueConstraintNotUpdated");

    ObjectNode edited = storedDocument(id).deepCopy();
    edited.put("schema:name", "Edited while disabled");
    HttpResponse<String> putReplace = send("PUT", path(id), json(edited), ownerAuth, etagOf(id), JSON, JSON);
    assertRefused(putReplace, 403, "valueConstraintNotUpdated");

    HttpResponse<String> patch = send("PATCH", path(id), "{\"schema:name\": \"Renamed while disabled\"}", ownerAuth, "*",
        MERGE_PATCH, JSON);
    assertRefused(patch, 403, "valueConstraintNotUpdated");

    Assertions.assertEquals(writes, WRITES.size(), "a refused write reached the artifact server: " + WRITES);
    Assertions.assertEquals(before, storedState(id));
    Assertions.assertEquals(404, send("GET", path(fresh), null, ownerAuth, null, JSON, JSON).statusCode());
  }

  @Test
  public void readsWorkWhateverTheSwitchSays() throws Exception {
    String id = createdValueConstraint("Readable with writes disabled");
    definitionWrites(false);

    HttpResponse<String> read = send("GET", path(id), null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(200, read.statusCode(), read.body());
    Assertions.assertEquals(storedDocument(id), JsonMapper.STRICT_MAPPER.readTree(read.body()));
    Assertions.assertEquals("\"" + REVISION_OF.get(id) + "\"", read.headers().firstValue("ETag").orElseThrow());

    for (String suffix : List.of("/details", "/permissions", "/report", "/versions", "/references")) {
      HttpResponse<String> answer = send("GET", path(id) + suffix, null, ownerAuth, null, null, JSON);
      Assertions.assertEquals(200, answer.statusCode(), suffix + ": " + answer.body());
    }
    HttpResponse<String> details = send("GET", path(id) + "/details", null, ownerAuth, null, null, JSON);
    Assertions.assertTrue(details.headers().firstValue("ETag").isPresent(), "details carry the graph revision");
  }

  @Test
  public void referencesListsReadableSchemasAndCountsRestrictedOnes() throws Exception {
    String id = createdValueConstraint("Referenced constraint");
    String readableFieldId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD);
    var readableField = new org.metadatacenter.model.folderserver.basic.FolderServerField();
    readableField.setId(readableFieldId);
    readableField.setName("Readable bound field");
    readableField.setVersion("1.0.0");
    readableField.setPublicationStatus("bibo:published");
    readableField.setOwnedBy(TestAuthUtil.getTestUser1(cedarConfig).getId());
    ownerFolderSession.createResourceAsChildOfId(readableField, homeFolderId);

    String privateTemplateId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    REFERENCES.put(id, List.of(readableFieldId, privateTemplateId));

    HttpResponse<String> response = send("GET", path(id) + "/references", null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode json = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals(2, json.path("totalCount").asInt(), response.body());
    Assertions.assertEquals(1, json.path("restrictedCount").asInt(), response.body());
    Assertions.assertEquals(1, json.path("references").size(), response.body());
    Assertions.assertEquals(readableFieldId, json.path("references").get(0).path("@id").asText());
    Assertions.assertEquals("field", json.path("references").get(0).path("resourceType").asText());
    Assertions.assertEquals("Readable bound field", json.path("references").get(0).path("schema:name").asText());
    Assertions.assertEquals("1.0.0", json.path("references").get(0).path("pav:version").asText());
    Assertions.assertEquals("bibo:published", json.path("references").get(0).path("bibo:status").asText());
    Assertions.assertFalse(response.body().contains(privateTemplateId), "private dependent ID must not leak");
  }

  // Authentication and access

  @Test
  public void anUnauthenticatedCallerIsRefusedBeforeAnythingElse() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Unauthenticated fixture");
    int writes = WRITES.size();
    Assertions.assertEquals(401, send("POST", "/value-constraints", json(minimalJson("Anonymous")), null, null, JSON, JSON)
        .statusCode());
    Assertions.assertEquals(401, send("GET", path(id), null, null, null, null, JSON).statusCode());
    Assertions.assertEquals(401, send("PUT", path(id), json(storedDocument(id)), null, "*", JSON, JSON).statusCode());
    Assertions.assertEquals(401, send("DELETE", path(id), null, null, "*", null, JSON).statusCode());
    Assertions.assertEquals(writes, WRITES.size());
  }

  @Test
  public void aCallerWithoutAccessCanNeitherReadNorChangeIt() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Private fixture");
    String before = storedState(id);
    int writes = WRITES.size();

    for (String suffix : List.of("", "/download", "/details", "/permissions", "/report", "/versions")) {
      int status = send("GET", path(id) + suffix, null, strangerAuth, null, null, JSON).statusCode();
      Assertions.assertTrue(Set.of(403, 404).contains(status), suffix + " answered " + status + " to a stranger");
    }
    ObjectNode edited = storedDocument(id).deepCopy();
    edited.put("schema:name", "Edited by a stranger");
    int put = send("PUT", path(id), json(edited), strangerAuth, etagOf(id), JSON, JSON).statusCode();
    Assertions.assertTrue(Set.of(403, 404).contains(put), "PUT answered " + put);
    int patch = send("PATCH", path(id), "{\"schema:name\": \"Renamed by a stranger\"}", strangerAuth, "*", MERGE_PATCH, JSON)
        .statusCode();
    Assertions.assertTrue(Set.of(403, 404).contains(patch), "PATCH answered " + patch);
    int grants = send("PUT", path(id) + "/permissions", "{\"userPermissions\": [], \"groupPermissions\": []}",
        strangerAuth, "*", JSON, JSON).statusCode();
    Assertions.assertTrue(Set.of(403, 404).contains(grants), "permissions PUT answered " + grants);

    Assertions.assertEquals(writes, WRITES.size(), "a refused write reached the artifact server: " + WRITES);
    Assertions.assertEquals(before, storedState(id));
  }

  @Test
  public void anIdentifierOfAnotherKindIsNotFound() throws Exception {
    definitionWrites(true);
    String fieldId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD);
    int writes = WRITES.size();
    Assertions.assertEquals(404, send("GET", path(fieldId), null, ownerAuth, null, null, JSON).statusCode());
    Assertions.assertEquals(404, send("PUT", path(fieldId), json(minimalJson("Wrong kind")), ownerAuth, null, JSON, JSON)
        .statusCode());
    Assertions.assertEquals(writes, WRITES.size());
  }

  // Create

  @Test
  public void aJsonCreateMintsADraftRegisteredInTheFolder() throws Exception {
    definitionWrites(true);
    HttpResponse<String> created = send("POST", "/value-constraints?folder_id=" + encode(homeFolderId.getId()),
        json(minimalJson("Specimen identifier")), ownerAuth, null, JSON, JSON);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    JsonNode body = JsonMapper.STRICT_MAPPER.readTree(created.body());
    String id = body.path("@id").asText();
    Assertions.assertTrue(id.startsWith(cedarConfig.getLinkedDataUtil().getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, "")), id);
    Assertions.assertEquals("\"" + REVISION_OF.get(id) + "\"", created.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals("0.0.1", body.path("pav:version").asText());
    Assertions.assertEquals("bibo:draft", body.path("bibo:status").asText());

    var registered = ownerFolderSession.findArtifactById(CedarValueConstraintId.build(id));
    Assertions.assertNotNull(registered, "the graph registers the new value constraint");
    Assertions.assertEquals(CedarResourceType.VALUE_CONSTRAINT, registered.getType());
    Assertions.assertEquals("Specimen identifier", registered.getName());
  }

  @Test
  public void aMinimalYamlCreateIsStoredAsTheEquivalentJson() throws Exception {
    definitionWrites(true);
    String yaml = """
        type: value-constraint
        name: Specimen identifier
        description: Study specimen codes begin with SP- and contain 3 to 13 uppercase letters or digits after the prefix.
        datatype: xsd:string
        minLength: 6
        maxLength: 16
        regex: '^SP-[A-Z0-9]+$'
        """;
    lastWrittenBody = null;
    HttpResponse<String> created = send("POST", "/value-constraints", yaml, ownerAuth, null, YAML, JSON);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    JsonNode sent = Objects.requireNonNull(lastWrittenBody, "no definition was written");
    Assertions.assertEquals(JSON_LD_TYPE, sent.path("@type").asText());
    Assertions.assertEquals("Specimen identifier", sent.path("schema:name").asText());
    Assertions.assertEquals("xsd:string", sent.at("/_valueConstraints/datatype").asText());
    Assertions.assertEquals(6, sent.at("/_valueConstraints/minLength").asInt());
    Assertions.assertEquals(16, sent.at("/_valueConstraints/maxLength").asInt());
    Assertions.assertEquals("^SP-[A-Z0-9]+$", sent.at("/_valueConstraints/regex").asText());
    Assertions.assertFalse(sent.hasNonNull("@id"), "a minimal create names no identity; the artifact server mints one");
  }

  @Test
  public void aCompactYamlBodyIsRefusedAndNothingIsWritten() throws Exception {
    definitionWrites(true);
    int writes = WRITES.size();
    String compact = "type: value-constraint\nname: Compact\nid: "
        + cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT)
        + "\ndatatype: xsd:string\n";
    HttpResponse<String> refused = send("POST", "/value-constraints", compact, ownerAuth, null, YAML, JSON);
    Assertions.assertEquals(400, refused.statusCode(), refused.body());
    Assertions.assertTrue(refused.body().contains("compact"), refused.body());
    Assertions.assertEquals(writes, WRITES.size());
  }

  @Test
  public void aCreateCanAnswerInYaml() throws Exception {
    definitionWrites(true);
    HttpResponse<String> created = send("POST", "/value-constraints", json(minimalJson("YAML only")), ownerAuth, null,
        JSON, YAML);
    Assertions.assertEquals(201, created.statusCode(), created.body());
    Assertions.assertEquals("type: value-constraint", created.body().lines().findFirst().orElse(""), created.body());
  }

  @Test
  public void aCreateThatStatesALaterLifecycleIsRefused() throws Exception {
    definitionWrites(true);
    int writes = WRITES.size();
    ObjectNode published = minimalJson("Published on arrival");
    published.put("bibo:status", "bibo:published");
    published.put("pav:version", "1.2.2");
    HttpResponse<String> refused = send("POST", "/value-constraints", json(published), ownerAuth, null, JSON, JSON);
    Assertions.assertEquals(400, refused.statusCode(), refused.body());
    Assertions.assertEquals(writes, WRITES.size());
  }

  // Read representations

  @Test
  public void readsNegotiateJsonAndYaml() throws Exception {
    String id = createdValueConstraint("Representation fixture");
    for (String suffix : List.of("", "/download", "?compact=true")) {
      var yaml = send("GET", path(id) + suffix, null, ownerAuth, null, null, YAML);
      Assertions.assertEquals(200, yaml.statusCode(), yaml.body());
      Assertions.assertEquals("type: value-constraint", yaml.body().lines().findFirst().orElse(""), yaml.body());
      if (suffix.equals("/download")) {
        Assertions.assertTrue(yaml.headers().firstValue("Content-Disposition").orElse("").contains(".yaml"));
      }
    }
    Assertions.assertEquals(400, send("GET", path(id) + "?format=yaml&format=json", null, ownerAuth, null, null, JSON).statusCode());
    Assertions.assertEquals(406, send("GET", path(id) + "?format=rdf-nquad", null, ownerAuth, null, null, JSON).statusCode());
    Assertions.assertEquals(400, send("GET", path(id) + "?format=turtle", null, ownerAuth, null, null, JSON).statusCode());

    HttpResponse<String> preferringYaml = send("GET", path(id), null, ownerAuth, null, null,
        "application/yaml, application/json;q=0.5");
    Assertions.assertEquals(200, preferringYaml.statusCode(), preferringYaml.body());
    Assertions.assertEquals("type: value-constraint", preferringYaml.body().lines().findFirst().orElse(""), preferringYaml.body());

    HttpResponse<String> asJson = send("GET", path(id) + "?format=json", null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(200, asJson.statusCode(), asJson.body());

    HttpResponse<String> download = send("GET", path(id) + "/download", null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(200, download.statusCode(), download.body());
    Assertions.assertTrue(download.headers().firstValue("Content-Disposition").orElse("").contains(".json"));
    Assertions.assertEquals(storedDocument(id), JsonMapper.STRICT_MAPPER.readTree(download.body()));
  }

  // Replace

  @Test
  public void aDraftIsReplacedOnlyUnderItsCurrentETag() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Replace fixture");
    ObjectNode edited = storedDocument(id).deepCopy();
    edited.put("schema:description", "Edited under its ETag");
    ((ObjectNode) edited.get("_valueConstraints")).put("maxLength", 12);

    String before = storedState(id);
    Assertions.assertEquals(428, send("PUT", path(id), json(edited), ownerAuth, null, JSON, JSON).statusCode());
    Assertions.assertEquals(412, send("PUT", path(id), json(edited), ownerAuth, "\"999\"", JSON, JSON).statusCode());
    Assertions.assertEquals(before, storedState(id));

    HttpResponse<String> replaced = send("PUT", path(id), json(edited), ownerAuth, etagOf(id), JSON, JSON);
    Assertions.assertEquals(200, replaced.statusCode(), replaced.body());
    Assertions.assertEquals(12, storedDocument(id).at("/_valueConstraints/maxLength").asInt());
    Assertions.assertEquals("Edited under its ETag", storedDocument(id).path("schema:description").asText());
  }

  @Test
  public void replacementCanNotChangeTheLifecycle() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Lifecycle fixture");
    String before = storedState(id);
    int writes = WRITES.size();
    for (Map.Entry<String, String> change : Map.of("pav:version", "1.0.0", "bibo:status", "bibo:published",
        "pav:previousVersion", cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT))
        .entrySet()) {
      ObjectNode edited = storedDocument(id).deepCopy();
      edited.put(change.getKey(), change.getValue());
      HttpResponse<String> refused = send("PUT", path(id), json(edited), ownerAuth, etagOf(id), JSON, JSON);
      Assertions.assertEquals(400, refused.statusCode(), change.getKey() + ": " + refused.body());
    }
    Assertions.assertEquals(writes, WRITES.size(), "a lifecycle change reached the artifact server: " + WRITES);
    Assertions.assertEquals(before, storedState(id));
  }

  @Test
  public void aVerbatimWriteIsNotOffered() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Verbatim fixture");
    String before = storedState(id);
    int writes = WRITES.size();
    HttpResponse<String> refused = send("PUT", path(id) + "?verbatim=true", json(storedDocument(id)), ownerAuth, etagOf(id),
        JSON, JSON);
    Assertions.assertEquals(400, refused.statusCode(), refused.body());
    Assertions.assertEquals(writes, WRITES.size());
    Assertions.assertEquals(before, storedState(id));
  }

  @Test
  public void aPublishedValueConstraintCanNotBeChanged() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Published fixture");
    markPublished(id);
    String before = storedState(id);
    int writes = WRITES.size();

    ObjectNode edited = storedDocument(id).deepCopy();
    edited.put("schema:name", "Edited after publication");
    HttpResponse<String> put = send("PUT", path(id), json(edited), ownerAuth, etagOf(id), JSON, JSON);
    assertRefused(put, 400, "publishedArtifactCanNotBeChanged");
    HttpResponse<String> patch = send("PATCH", path(id), "{\"schema:name\": \"Renamed after publication\"}", ownerAuth,
        "*", MERGE_PATCH, JSON);
    Assertions.assertEquals(400, patch.statusCode(), patch.body());

    Assertions.assertEquals(writes, WRITES.size(), "a change to a published definition reached the artifact server");
    Assertions.assertEquals(before, storedState(id));
  }

  // Patch

  @Test
  public void aPatchChangesOnlyTheNameOrDescription() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Patch fixture");
    JsonNode rulesBefore = storedDocument(id).get("_valueConstraints").deepCopy();

    Assertions.assertEquals(428, send("PATCH", path(id), "{\"schema:name\": \"No precondition\"}", ownerAuth, null,
        MERGE_PATCH, JSON).statusCode());
    HttpResponse<String> open = send("PATCH", path(id), "{\"isOpen\": true}", ownerAuth, "*", MERGE_PATCH, JSON);
    Assertions.assertEquals(200, open.statusCode(), open.body());
    Assertions.assertEquals(200, send("GET", "/open" + path(id) + "/download", null, null, null, null, JSON).statusCode());
    var closed = send("PATCH", path(id), "{\"isOpen\": false}", ownerAuth,
        open.headers().firstValue("ETag").orElseThrow(), MERGE_PATCH, JSON);
    Assertions.assertEquals(200, closed.statusCode(), closed.body());
    Assertions.assertEquals(401, send("GET", "/open" + path(id) + "/download", null, ownerAuth, null, null, JSON).statusCode());
    HttpResponse<String> other = send("PATCH", path(id), "{\"_valueConstraints\": {}}", ownerAuth, "*", MERGE_PATCH, JSON);
    Assertions.assertEquals(400, other.statusCode(), other.body());

    HttpResponse<String> renamed = send("PATCH", path(id), "{\"schema:name\": \"Patched name\"}", ownerAuth, "*",
        MERGE_PATCH, JSON);
    Assertions.assertEquals(200, renamed.statusCode(), renamed.body());
    Assertions.assertEquals("Patched name", storedDocument(id).path("schema:name").asText());
    Assertions.assertEquals(rulesBefore, storedDocument(id).get("_valueConstraints"));
    Assertions.assertEquals("Patched name",
        ownerFolderSession.findArtifactById(CedarValueConstraintId.build(id)).getName());
  }

  private static String acl(boolean grant) throws Exception {
    var body = new ResourcePermissionsRequest();
    body.setOwner(new ResourcePermissionUser(TestAuthUtil.getTestUser1(cedarConfig).getId()));
    if (grant) {
      body.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
          new ResourcePermissionUser(TestAuthUtil.getTestUser2(cedarConfig).getId()), ResourceRole.VIEWER));
    }
    return JsonMapper.STRICT_MAPPER.writeValueAsString(body);
  }

  @Test
  public void grantAndRevocationEnforceThePermissionRevisionSeparatelyFromTheContent() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Viewer access");
    String permissions = path(id) + "/permissions";
    String before = storedState(id);
    int writes = WRITES.size();
    String tag = send("GET", permissions, null, ownerAuth, null, null, JSON).headers().firstValue("ETag").orElseThrow();
    var granted = send("PUT", permissions, acl(true), ownerAuth, tag, JSON, JSON);
    Assertions.assertEquals(200, granted.statusCode(), granted.body());
    String current = granted.headers().firstValue("ETag").orElseThrow();
    Assertions.assertNotEquals(tag, current);
    Assertions.assertEquals(200, send("GET", path(id), null, strangerAuth, null, null, JSON).statusCode());
    Assertions.assertEquals(403, send("PUT", path(id), json(storedDocument(id)), strangerAuth, etagOf(id), JSON, JSON).statusCode());
    Assertions.assertEquals(403, send("PUT", permissions, acl(false), strangerAuth, current, JSON, JSON).statusCode());
    Assertions.assertEquals(412, send("PUT", permissions, acl(false), ownerAuth, tag, JSON, JSON).statusCode());
    Assertions.assertEquals(200, send("GET", path(id), null, strangerAuth, null, null, YAML).statusCode());
    var revoked = send("PUT", permissions, acl(false), ownerAuth, current, JSON, JSON);
    Assertions.assertEquals(200, revoked.statusCode(), revoked.body());
    Assertions.assertEquals(403, send("GET", path(id), null, strangerAuth, null, null, JSON).statusCode());
    Assertions.assertEquals(writes, WRITES.size());
    Assertions.assertEquals(before, storedState(id));
  }

  @Test
  public void movingAConstraintRecalculatesInheritedGrantsWithoutChangingTheDocument() throws Exception {
    String id = createdValueConstraint("Shared through its parent");
    var folder = new org.metadatacenter.model.folderserver.basic.FolderServerFolder();
    folder.setName("A shared collection");
    folder.setDescription("Only the folder is shared");
    CedarFolderId target = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    Assertions.assertNotNull(ownerFolderSession.createFolderAsChildOfId(folder, homeFolderId, target));
    String permissions = "/folders/" + encode(target.getId()) + "/permissions";
    var share = send("PUT", permissions, acl(true), ownerAuth, "*", JSON, JSON);
    Assertions.assertEquals(200, share.statusCode(), share.body());
    int writes = WRITES.size();
    String before = storedState(id);
    String route = "/command/move-resource-to-folder";
    String move = JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("@id", id, "targetFolderId", target.getId()));
    Assertions.assertEquals(403, send("POST", route, move, strangerAuth, "*", JSON, JSON).statusCode());
    Assertions.assertEquals(428, send("POST", route, move, ownerAuth, null, JSON, JSON).statusCode());
    Assertions.assertEquals(403, send("GET", path(id), null, strangerAuth, null, null, JSON).statusCode());
    var moved = send("POST", route, move, ownerAuth, "*", JSON, JSON);
    Assertions.assertEquals(200, moved.statusCode(), moved.body());
    Assertions.assertEquals(200, send("GET", path(id), null, strangerAuth, null, null, JSON).statusCode());
    String back = JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of("@id", id, "targetFolderId", homeFolderId.getId()));
    Assertions.assertEquals(403, send("POST", route, back, strangerAuth, "*", JSON, JSON).statusCode());
    Assertions.assertEquals(200, send("POST", route, back, ownerAuth, "*", JSON, JSON).statusCode());
    Assertions.assertEquals(403, send("GET", path(id), null, strangerAuth, null, null, JSON).statusCode());
    Assertions.assertEquals(writes, WRITES.size());
    Assertions.assertEquals(before, storedState(id));
  }

  @Test
  public void ownershipDoesNotGrantMissingTypePermissions() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Limited account");
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var users = TestAuthUtil.getInMemoryUserService(cedarConfig);
    var original = List.copyOf(owner.getPermissions());
    var limited = original.stream().filter(name -> !name.contains("value-constraint")).toList();
    Assertions.assertTrue(limited.size() < original.size());
    int writes = WRITES.size();
    try {
      users.replaceRolesAndPermissions(owner.getResourceId(), owner.getRoles(), limited);
      for (String suffix : List.of("", "/download", "/permissions", "/details", "/versions", "/report")) {
        var read = send("GET", path(id) + suffix, null, ownerAuth, null, null, JSON);
        Assertions.assertEquals(403, read.statusCode(), suffix + " " + read.body());
      }
      var create = send("POST", "/value-constraints", json(minimalJson("Forbidden")), ownerAuth, null, JSON, JSON);
      Assertions.assertEquals(403, create.statusCode(), create.body());
      var put = send("PUT", path(id), json(storedDocument(id)), ownerAuth, etagOf(id), JSON, JSON);
      Assertions.assertEquals(403, put.statusCode(), put.body());
      Assertions.assertEquals(writes, WRITES.size());
      // Transfer uses the owner's sharing capability and the permissions ETag, independently of
      // the type-specific permissions required to read and edit the document.
      String transferBody = JsonMapper.STRICT_MAPPER.writeValueAsString(Map.of(
          "newOwnerId", TestAuthUtil.getTestUser2(cedarConfig).getId()));
      var transfer = send("PATCH", path(id) + "/permissions", transferBody, ownerAuth, "*", JSON, JSON);
      Assertions.assertEquals(200, transfer.statusCode(), transfer.body());
      Assertions.assertEquals(TestAuthUtil.getTestUser2(cedarConfig).getId(),
          JsonMapper.STRICT_MAPPER.readTree(transfer.body()).at("/owner/@id").asText());
      Assertions.assertEquals(writes, WRITES.size());
    } finally {
      users.replaceRolesAndPermissions(owner.getResourceId(), owner.getRoles(), original);
    }
  }

  // Lifecycle: publication only through its own route, successors only from an exact published revision

  @Test
  public void aDraftIsNeitherPublishedThroughAFieldRouteNorDrafted() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Lifecycle route fixture");
    String before = storedState(id);
    int writes = WRITES.size();

    HttpResponse<String> viaFieldRoute = send("PATCH", "/template-fields/" + encode(id) + "/publication",
        "{\"newVersion\": \"1.0.0\"}", ownerAuth, "*", JSON, JSON);
    Assertions.assertEquals(400, viaFieldRoute.statusCode(), viaFieldRoute.body());
    Assertions.assertTrue(viaFieldRoute.body().contains("invalidInput"), viaFieldRoute.body());

    // A successor needs a published predecessor; this one is a draft.
    HttpResponse<String> draft = send("POST", "/command/create-draft-artifact", draftCommand(id, "0.0.2"),
        ownerAuth, null, JSON, JSON);
    Assertions.assertEquals(400, draft.statusCode(), draft.body());

    Assertions.assertEquals(writes, WRITES.size(), "a lifecycle command reached the artifact server: " + WRITES);
    Assertions.assertEquals(before, storedState(id));
  }

  @Test
  public void interruptedPublicationIsRecoveredOnceWithoutPublishingOrOverwritingACompetingEdit() throws Exception {
    definitionWrites(true);
    var recovery = Objects.requireNonNull(AbstractResourceServerResource.versionProjectionService).publications();
    var context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser2(cedarConfig));
    String id = createdValueConstraint("Interrupted publication");
    String job = recovery.prepare(id, etagOf(id), "1.2.2");
    var aid = CedarValueConstraintId.build(id);
    int writes = WRITES.size();
    makePublicationDue(job);
    recovery.resume(cedarConfig, context);
    Assertions.assertEquals("bibo:draft", Objects.requireNonNull(((org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact)
        ownerFolderSession.findArtifactById(aid)).getPublicationStatus()).getValue());
    storedDocument(id).put("bibo:status", "bibo:published").put("pav:version", "1.2.2")
        .put("oslc:modifiedBy", TestAuthUtil.getTestUser1(cedarConfig).getId())
        .put("pav:lastUpdatedOn", "2026-12-01T01:02:03Z");
    REVISION_OF.compute(id, (key, old) -> old + 1);
    makePublicationDue(job);
    recovery.resume(cedarConfig, context);
    recovery.resume(cedarConfig, context);
    var graph = (org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact)
        ownerFolderSession.findArtifactById(aid);
    Assertions.assertEquals("bibo:published", Objects.requireNonNull(graph.getPublicationStatus()).getValue());
    Assertions.assertEquals("1.2.2", Objects.requireNonNull(graph.getVersion()).getValue());
    Assertions.assertEquals(TestAuthUtil.getTestUser1(cedarConfig).getId(), graph.getLastUpdatedBy());
    Assertions.assertEquals(writes, WRITES.size());
    try (var driver = org.metadatacenter.server.neo4j.Neo4jDrivers.open(cedarConfig);
         var session = driver.session()) {
      var row = session.run("OPTIONAL MATCH (p:CedarVersionProjection {resourceId:$id}) "
          + "OPTIONAL MATCH (j:CedarValueConstraintPublication {job:$job}) "
          + "RETURN count(p) AS projections, count(j) AS outstanding", Map.of("id", id, "job", job)).single();
      Assertions.assertEquals(1, row.get("projections").asInt());
      Assertions.assertEquals(0, row.get("outstanding").asInt());
    }

    String other = createdValueConstraint("Another editor won");
    String rejected = recovery.prepare(other, etagOf(other), "1.2.2");
    storedDocument(other).put("schema:description", "A concurrent draft edit");
    REVISION_OF.compute(other, (key, old) -> old + 1);
    makePublicationDue(rejected);
    recovery.resume(cedarConfig, context);
    var competing = (org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact)
        ownerFolderSession.findArtifactById(CedarValueConstraintId.build(other));
    Assertions.assertEquals("bibo:draft", Objects.requireNonNull(competing.getPublicationStatus()).getValue());
  }

  @Test
  public void aPendingPublicationWhoseDocumentIsGoneIsDiscardedWithoutTouchingTheGraph() throws Exception {
    definitionWrites(true);
    var recovery = Objects.requireNonNull(AbstractResourceServerResource.versionProjectionService).publications();
    var context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser2(cedarConfig));
    String id = createdValueConstraint("Removed before recovery");
    String job = recovery.prepare(id, etagOf(id), "1.2.2");
    // The artifact server no longer holds the document, so it answers the relay's read with 404.
    STORED.remove(id);
    int writes = WRITES.size();
    makePublicationDue(job);
    recovery.resume(cedarConfig, context);

    var graph = (org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact)
        ownerFolderSession.findArtifactById(CedarValueConstraintId.build(id));
    Assertions.assertEquals("bibo:draft", Objects.requireNonNull(graph.getPublicationStatus()).getValue());
    Assertions.assertEquals(writes, WRITES.size(), "recovery must not write to the artifact server");
    try (var driver = org.metadatacenter.server.neo4j.Neo4jDrivers.open(cedarConfig);
         var session = driver.session()) {
      Assertions.assertEquals(0, session.run("MATCH (j:CedarValueConstraintPublication {job:$job}) RETURN count(j) AS n",
          Map.of("job", job)).single().get("n").asInt(), "a publication of a missing document stays pending");
    }
  }

  @Test
  public void anUnlandedPublicationExpiresOnlyOnTheLastAttemptWithoutChangingTheDraft() throws Exception {
    definitionWrites(true);
    var recovery = Objects.requireNonNull(AbstractResourceServerResource.versionProjectionService).publications();
    var context = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser2(cedarConfig));
    String id = createdValueConstraint("Delayed publication timeout");
    String job = recovery.prepare(id, etagOf(id), "1.2.2");
    int writes = WRITES.size();
    try (var driver = org.metadatacenter.server.neo4j.Neo4jDrivers.open(cedarConfig);
         var session = driver.session()) {
      var params = Map.<String, Object>of("job", job);
      String match = "MATCH (j:CedarValueConstraintPublication {job:$job}) ";
      session.run(match + "SET j.attempts=22, j.due=0 RETURN j.job", params).single();
      recovery.resume(cedarConfig, context);
      Assertions.assertEquals(23, session.run(match + "RETURN j.attempts AS attempts", params)
          .single().get("attempts").asInt());
      makePublicationDue(job);
      recovery.resume(cedarConfig, context);
      Assertions.assertEquals(0, session.run(match + "RETURN count(j) AS n", params).single().get("n").asInt());
    }
    Assertions.assertEquals(writes, WRITES.size());
    Assertions.assertEquals("bibo:draft", storedDocument(id).path("bibo:status").asText());
  }

  private static void makePublicationDue(String job) {
    try (var driver = org.metadatacenter.server.neo4j.Neo4jDrivers.open(cedarConfig);
         var session = driver.session()) {
      session.run("MATCH (j:CedarValueConstraintPublication {job:$job}) SET j.due=0 RETURN j.job",
          Map.of("job", job)).single();
    }
  }

  @Test
  public void retryWithCurrentTagRepairsOnlyTheGraphAfterALostPublicationResponse() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Lost publication response");
    String endpoint = path(id) + "/publication";
    String stale = etagOf(id);
    // Only the artifact server committed. The folder still reports the original draft.
    storedDocument(id).put("bibo:status", "bibo:published").put("pav:version", "1.2.2");
    REVISION_OF.compute(id, (key, old) -> old + 1);
    int writes = WRITES.size();
    String command = "{\"newVersion\":\"1.2.2\"}";
    Assertions.assertEquals(412, send("PATCH", endpoint, command, ownerAuth, stale, JSON, JSON).statusCode());
    Assertions.assertEquals(400, send("PATCH", endpoint, "{\"newVersion\":\"1.3.0\"}", ownerAuth, etagOf(id),
        JSON, JSON).statusCode());
    var repaired = send("PATCH", endpoint, command, ownerAuth, etagOf(id), JSON, JSON);
    Assertions.assertEquals(200, repaired.statusCode(), repaired.body());
    var graph = (org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact)
        ownerFolderSession.findArtifactById(CedarValueConstraintId.build(id));
    Assertions.assertEquals("bibo:published", Objects.requireNonNull(graph.getPublicationStatus()).getValue());
    Assertions.assertEquals("1.2.2", Objects.requireNonNull(graph.getVersion()).getValue());
    Assertions.assertEquals(writes, WRITES.size(), "repair must not rewrite any document");
  }

  @Test
  public void aPublishedValueConstraintGetsASuccessorByThePostTransition() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Successor fixture");
    markPublished(id);
    String before = storedState(id);

    lastWrittenBody = null;
    lastWriteQuery = null;
    HttpResponse<String> drafted = send("POST", "/command/create-draft-artifact", draftCommand(id, "0.0.2"),
        ownerAuth, null, JSON, JSON);
    Assertions.assertEquals(201, drafted.statusCode(), drafted.body());

    Assertions.assertEquals("POST " + COLLECTION, WRITES.get(WRITES.size() - 1));
    Assertions.assertEquals("value_constraint_transition=successor", lastWriteQuery,
        "only the resource server's successor transition may accompany the create");
    JsonNode successor = Objects.requireNonNull(lastWrittenBody, "no successor was written");
    Assertions.assertEquals(id, successor.path("pav:previousVersion").asText());
    Assertions.assertEquals("bibo:draft", successor.path("bibo:status").asText());
    Assertions.assertEquals("0.0.2", successor.path("pav:version").asText());
    Assertions.assertNotEquals(id, JsonMapper.STRICT_MAPPER.readTree(drafted.body()).path("@id").asText());
    Assertions.assertEquals(before, storedState(id), "the published predecessor must not change");
  }

  @Test
  public void successorSharingIsOptInAndRevocationIsLocalToEachRevision() throws Exception {
    definitionWrites(true);
    for (boolean propagate : List.of(false, true)) {
      String id = createdValueConstraint("Shared predecessor " + propagate);
      markPublished(id);
      String permissions = path(id) + "/permissions";
      var granted = send("PUT", permissions, acl(true), ownerAuth, "*", JSON, JSON);
      Assertions.assertEquals(200, granted.statusCode(), granted.body());
      Assertions.assertEquals(200, send("GET", path(id), null, strangerAuth, null, null, JSON).statusCode());

      ObjectNode command = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(draftCommand(id, "0.0.2"));
      command.put("propagateSharing", propagate);
      var drafted = send("POST", "/command/create-draft-artifact", json(command), ownerAuth, null, JSON, JSON);
      Assertions.assertEquals(201, drafted.statusCode(), drafted.body());
      String draft = JsonMapper.STRICT_MAPPER.readTree(drafted.body()).path("@id").asText();
      Assertions.assertEquals(id, storedDocument(draft).path("pav:previousVersion").asText());
      int expected = propagate ? 200 : 403;
      Assertions.assertEquals(expected, send("GET", path(draft), null, strangerAuth, null, null, JSON).statusCode());

      int writes = WRITES.size();
      var revoked = send("PUT", permissions, acl(false), ownerAuth, "*", JSON, JSON);
      Assertions.assertEquals(200, revoked.statusCode(), revoked.body());
      Assertions.assertEquals(403, send("GET", path(id), null, strangerAuth, null, null, JSON).statusCode());
      Assertions.assertEquals(expected, send("GET", path(draft), null, strangerAuth, null, null, JSON).statusCode());
      Assertions.assertEquals(writes, WRITES.size(), "revoking access must not rewrite either revision");
    }
  }

  @Test
  public void aSuccessorIsRefusedWhileDefinitionWritesAreDisabled() throws Exception {
    String id = createdValueConstraint("Disabled successor fixture");
    markPublished(id);
    String before = storedState(id);
    int writes = WRITES.size();

    definitionWrites(false);
    try {
      HttpResponse<String> refused = send("POST", "/command/create-draft-artifact", draftCommand(id, "0.0.2"),
          ownerAuth, null, JSON, JSON);
      assertRefused(refused, 403, "valueConstraintNotCreated");
      Assertions.assertEquals(writes, WRITES.size(), "a refused successor reached the artifact server: " + WRITES);
      Assertions.assertEquals(before, storedState(id));
    } finally {
      definitionWrites(true);
    }
  }

  /**
   * A successor can be drafted at the identity the caller chose, as a field, element or template can, by a PUT with
   * the resource server's successor transition. A repeat of the command, as after a lost answer, finds the
   * identity taken and writes nothing, and the predecessor can not gain a second successor at another identity.
   */
  @Test
  public void aSuccessorIsDraftedAtTheIdentityTheCallerChoseAndARepeatFindsItTaken() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Chosen successor fixture");
    markPublished(id);
    String before = storedState(id);

    String chosen = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode command = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(draftCommand(id, "0.0.2"));
    command.put("draftId", chosen);
    lastWrittenBody = null;
    lastWriteQuery = null;
    HttpResponse<String> drafted = send("POST", "/command/create-draft-artifact", command.toString(), ownerAuth, null,
        JSON, JSON);
    Assertions.assertEquals(201, drafted.statusCode(), drafted.body());
    Assertions.assertEquals(chosen, JsonMapper.STRICT_MAPPER.readTree(drafted.body()).path("@id").asText());
    Assertions.assertTrue(drafted.headers().firstValue("Location").orElseThrow().endsWith(
        chosen.substring(chosen.lastIndexOf('/') + 1)), drafted.headers().toString());
    Assertions.assertEquals("PUT " + chosen, WRITES.get(WRITES.size() - 1));
    Assertions.assertEquals("value_constraint_transition=successor", lastWriteQuery,
        "only the resource server's successor transition may accompany the create");
    JsonNode successor = Objects.requireNonNull(lastWrittenBody, "no successor was written");
    Assertions.assertEquals(chosen, successor.path("@id").asText());
    Assertions.assertEquals(id, successor.path("pav:previousVersion").asText());
    Assertions.assertEquals("bibo:draft", successor.path("bibo:status").asText());
    Assertions.assertEquals("0.0.2", successor.path("pav:version").asText());
    var node = (org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact)
        ownerFolderSession.findArtifactById(CedarValueConstraintId.build(chosen));
    Assertions.assertNotNull(node, "the successor was not registered in the graph");
    Assertions.assertEquals(id, Objects.requireNonNull(node.getPreviousVersion()).getId());
    Assertions.assertEquals(before, storedState(id), "the published predecessor must not change");

    int writes = WRITES.size();
    HttpResponse<String> repeated = send("POST", "/command/create-draft-artifact", command.toString(), ownerAuth,
        null, JSON, JSON);
    assertRefused(repeated, 409, "nodeAlreadyPresent");
    String elsewhere = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    command.put("draftId", elsewhere);
    int second = send("POST", "/command/create-draft-artifact", command.toString(), ownerAuth, null, JSON, JSON)
        .statusCode();
    Assertions.assertTrue(second >= 400 && second < 500, "a second successor answered " + second);
    String field = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD);
    command.put("draftId", field);
    assertRefused(send("POST", "/command/create-draft-artifact", command.toString(), ownerAuth, null, JSON, JSON),
        400, "invalidData");
    Assertions.assertEquals(writes, WRITES.size(), "a refused successor reached the artifact server: " + WRITES);
    Assertions.assertNull(ownerFolderSession.findArtifactById(CedarValueConstraintId.build(elsewhere)));
  }

  @Test
  public void aSuccessorCanNotSendTheTransitionItself() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Successor input fixture");
    markPublished(id);
    String before = storedState(id);
    int writes = WRITES.size();

    assertRefused(send("POST", "/command/create-draft-artifact?value_constraint_transition=successor",
        draftCommand(id, "0.0.2"), ownerAuth, null, JSON, JSON), 400, "invalidInput");

    int stranger = send("POST", "/command/create-draft-artifact", draftCommand(id, "0.0.2"), strangerAuth, null, JSON,
        JSON).statusCode();
    Assertions.assertTrue(Set.of(403, 404).contains(stranger), "a stranger's successor answered " + stranger);

    Assertions.assertEquals(writes, WRITES.size(), "a refused successor reached the artifact server: " + WRITES);
    Assertions.assertEquals(before, storedState(id));
  }

  @Test
  public void deletionRequiresAuthorizationEnabledWritesAndTheCurrentTag() throws Exception {
    definitionWrites(true);
    String id = createdValueConstraint("Deletion fixture");
    String before = storedState(id);
    int writes = WRITES.size();

    String tag = etagOf(id);
    definitionWrites(false);
    assertRefused(send("DELETE", path(id), null, ownerAuth, tag, null, JSON), 403, "valueConstraintNotDeleted");
    definitionWrites(true);
    Assertions.assertEquals(428, send("DELETE", path(id), null, ownerAuth, null, null, JSON).statusCode());
    Assertions.assertEquals(412, send("DELETE", path(id), null, ownerAuth, "\"9999999\"", null, JSON).statusCode());
    int stranger = send("DELETE", path(id), null, strangerAuth, etagOf(id), null, JSON).statusCode();
    Assertions.assertTrue(Set.of(403, 404).contains(stranger), "a stranger's delete answered " + stranger);

    Assertions.assertEquals(writes, WRITES.size(), "a deletion reached the artifact server: " + WRITES);
    Assertions.assertEquals(before, storedState(id));
    Assertions.assertNotNull(ownerFolderSession.findArtifactById(CedarValueConstraintId.build(id)));
    Assertions.assertEquals(204, send("DELETE", path(id), null, ownerAuth, tag, null, JSON).statusCode());
    Assertions.assertNull(ownerFolderSession.findArtifactById(CedarValueConstraintId.build(id)));
  }

  // Composed coded definitions

  @Test
  public void aComposedDefinitionIsCreatedWhenTheCallerMayReadEveryReferenceItNames() throws Exception {
    String hidden = strangersPublished("Stranger's private leaf", classes("9000001"));
    String parent = ownersPublished("Readable parent", list(reference(hidden, "1.0.0")));
    String withdrawn = ownersPublished("Readable exclusion", classes("9000002"));
    ObjectNode body = composed("Composed through the API", list(intersection(classOperand("0000066"),
        reference(parent, "1.0.0"))));
    ((ObjectNode) body.get("_valueConstraints")).set("exclude", list(reference(withdrawn, "1.0.0")));
    EXACT_READS.clear();

    HttpResponse<String> created = send("POST", "/value-constraints", json(body), ownerAuth, null, JSON, JSON);

    Assertions.assertEquals(201, created.statusCode(), created.body());
    String id = JsonMapper.STRICT_MAPPER.readTree(created.body()).path("@id").asText();
    Assertions.assertEquals(body.get("_valueConstraints"), storedDocument(id).get("_valueConstraints"));
    Assertions.assertEquals(List.of(hidden), EXACT_READS,
        "only the dependency the caller did not name is read as its exact publication");
    Assertions.assertFalse(created.body().contains("9000001"), "the private dependency's rules are not returned");
  }

  @Test
  public void aNewReferenceToAPrivateOrMissingRevisionIsRefusedAlikeAndNothingIsWritten() throws Exception {
    String hidden = strangersPublished("Stranger's private target", classes("9000003"));
    String missing = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    int writes = WRITES.size();
    EXACT_READS.clear();

    HttpResponse<String> privateTarget = send("POST", "/value-constraints",
        json(composed("Refers to a private target", list(reference(hidden, "1.0.0")))), ownerAuth, null, JSON, JSON);
    HttpResponse<String> missingTarget = send("POST", "/value-constraints",
        json(composed("Refers to a private target", list(reference(missing, "1.0.0")))), ownerAuth, null, JSON, JSON);

    for (HttpResponse<String> refused : List.of(privateTarget, missingTarget)) {
      assertRefused(refused, 403, "valueConstraintNotCreated");
      Assertions.assertEquals("dependency-unavailable", reason(refused), refused.body());
      Assertions.assertFalse(refused.body().contains(hidden), "the refusal names the hidden revision");
    }
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(missingTarget.body()),
        JsonMapper.STRICT_MAPPER.readTree(privateTarget.body()), "a private revision is refused as a missing one is");
    Assertions.assertEquals(List.of(), EXACT_READS, "a new reference is never read without the caller's permission");
    Assertions.assertEquals(writes, WRITES.size(), "a refused create reached the artifact server: " + WRITES);
  }

  @Test
  public void aReferenceToADraftAMismatchedVersionOrACycleIsRefused() throws Exception {
    String draft = createdValueConstraint("Draft target");
    String published = ownersPublished("Published target", classes("9000004"));
    String cycleA = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    String cycleB = ownersPublished("Cycle B", list(reference(cycleA, "1.0.0")));
    ownersPublished(cycleA, "Cycle A", list(reference(cycleB, "1.0.0")));
    int writes = WRITES.size();

    HttpResponse<String> toDraft = send("POST", "/value-constraints",
        json(composed("Refers to a draft", list(reference(draft, "0.0.1")))), ownerAuth, null, JSON, JSON);
    assertRefused(toDraft, 400, "valueConstraintNotCreated");
    Assertions.assertEquals("not-published", reason(toDraft));
    HttpResponse<String> mismatch = send("POST", "/value-constraints",
        json(composed("Refers to another version", list(reference(published, "2.0.0")))), ownerAuth, null, JSON, JSON);
    assertRefused(mismatch, 400, "valueConstraintNotCreated");
    Assertions.assertEquals("version-mismatch", reason(mismatch));
    HttpResponse<String> cycle = send("POST", "/value-constraints",
        json(composed("Enters a cycle", list(reference(cycleA, "1.0.0")))), ownerAuth, null, JSON, JSON);
    assertRefused(cycle, 400, "valueConstraintNotCreated");
    Assertions.assertEquals("invalid-rule", reason(cycle));
    Assertions.assertEquals("dependency-cycle",
        JsonMapper.STRICT_MAPPER.readTree(cycle.body()).at("/parameters/failure").asText());
    Assertions.assertEquals(writes, WRITES.size(), "a refused create reached the artifact server: " + WRITES);
  }

  @Test
  public void anUpdateRetainsAPrivateReferenceItAlreadyStatesButCanNotAddOne() throws Exception {
    String retained = strangersPublished("Retained private target", classes("9000005"));
    String added = strangersPublished("Added private target", classes("9000006"));
    String id = createdValueConstraint("Update with a retained reference");
    // As if the reference had been authorized when it was written, before the target became private.
    ((ObjectNode) storedDocument(id).putObject("_valueConstraints").put("datatype", "iri"))
        .set("values", list(reference(retained, "1.0.0")));
    REVISION_OF.compute(id, (key, old) -> old + 1);

    ObjectNode renamed = storedDocument(id).deepCopy();
    renamed.put("schema:description", "The retained reference is unchanged.");
    EXACT_READS.clear();
    HttpResponse<String> kept = send("PUT", path(id), json(renamed), ownerAuth, etagOf(id), JSON, JSON);
    Assertions.assertEquals(200, kept.statusCode(), kept.body());
    Assertions.assertEquals(List.of(retained), EXACT_READS, "a retained reference is read as its exact publication");

    ObjectNode adding = storedDocument(id).deepCopy();
    ((com.fasterxml.jackson.databind.node.ArrayNode) adding.at("/_valueConstraints/values"))
        .add(reference(added, "1.0.0"));
    String before = storedState(id);
    int writes = WRITES.size();
    HttpResponse<String> refused = send("PUT", path(id), json(adding), ownerAuth, etagOf(id), JSON, JSON);
    assertRefused(refused, 403, "valueConstraintNotUpdated");
    Assertions.assertEquals("dependency-unavailable", reason(refused));
    Assertions.assertEquals(writes, WRITES.size(), "a refused update reached the artifact server: " + WRITES);
    Assertions.assertEquals(before, storedState(id));
  }

  @Test
  public void publicationChecksEveryReferenceAgain() throws Exception {
    String hidden = strangersPublished("Private dependency of a publication", classes("9000007"));
    String parent = ownersPublished("Readable parent of a publication", list(reference(hidden, "1.0.0")));
    String id = createdValueConstraint("Composed publication");
    ((ObjectNode) storedDocument(id).putObject("_valueConstraints").put("datatype", "iri"))
        .set("values", list(reference(parent, "1.0.0")));
    REVISION_OF.compute(id, (key, old) -> old + 1);
    EXACT_READS.clear();

    HttpResponse<String> published = send("PATCH", path(id) + "/publication", "{\"newVersion\": \"1.0.0\"}",
        ownerAuth, etagOf(id), JSON, JSON);
    Assertions.assertEquals(200, published.statusCode(), published.body());
    Assertions.assertEquals(List.of(parent, hidden), EXACT_READS, "publication reads every reference exactly");
    Assertions.assertEquals("bibo:published", storedDocument(id).path("bibo:status").asText());

    // A draft whose reference no longer resolves is not published, and nothing is written.
    String gone = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    String stale = createdValueConstraint("Stale publication");
    ((ObjectNode) storedDocument(stale).putObject("_valueConstraints").put("datatype", "iri"))
        .set("values", list(reference(gone, "1.0.0")));
    REVISION_OF.compute(stale, (key, old) -> old + 1);
    String before = storedState(stale);
    int writes = WRITES.size();
    HttpResponse<String> refused = send("PATCH", path(stale) + "/publication", "{\"newVersion\": \"1.0.0\"}",
        ownerAuth, etagOf(stale), JSON, JSON);
    assertRefused(refused, 403, "valueConstraintNotUpdated");
    Assertions.assertEquals(writes, WRITES.size(), "a refused publication reached the artifact server: " + WRITES);
    Assertions.assertEquals(before, storedState(stale));
  }

  @Test
  public void aReferencingValueConstraintIsListedAndBlocksDeletion() throws Exception {
    String referenced = ownersPublished("Referenced by others", classes("9000008"));
    String readable = ownersPublished("Readable referrer", list(reference(referenced, "1.0.0")));
    String hidden = strangersPublished("Private referrer", list(reference(referenced, "1.0.0")));
    REFERENCES.put(referenced, List.of(readable, hidden));
    IN_USE.add(referenced);

    HttpResponse<String> references = send("GET", path(referenced) + "/references", null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(200, references.statusCode(), references.body());
    JsonNode answer = JsonMapper.STRICT_MAPPER.readTree(references.body());
    Assertions.assertEquals(2, answer.path("totalCount").asInt(), references.body());
    Assertions.assertEquals(1, answer.path("restrictedCount").asInt(), references.body());
    Assertions.assertEquals(1, answer.path("references").size(), references.body());
    Assertions.assertEquals(readable, answer.at("/references/0/@id").asText());
    Assertions.assertEquals("value-constraint", answer.at("/references/0/resourceType").asText());
    Assertions.assertFalse(references.body().contains(hidden), "the private referrer's identifier leaked");
    Assertions.assertFalse(references.body().contains("Private referrer"), "the private referrer's name leaked");

    HttpResponse<String> blocked = send("DELETE", path(referenced), null, ownerAuth, etagOf(referenced), null, JSON);
    Assertions.assertEquals(409, blocked.statusCode(), blocked.body());
    Assertions.assertNotNull(ownerFolderSession.findArtifactById(CedarValueConstraintId.build(referenced)),
        "a refused deletion removed the graph node");

    IN_USE.remove(referenced);
    Assertions.assertEquals(204, send("DELETE", path(referenced), null, ownerAuth, etagOf(referenced), null, JSON)
        .statusCode());
  }

  // Exact version reads

  /**
   * A read with exact_version answers only the published revision with that identifier and version, in the
   * representation the request negotiates, and 304 when If-None-Match names its tag. Every other selector, a draft
   * and another version answer one 404, and only once the caller is shown to be able to read the value constraint.
   */
  @Test
  public void anExactVersionReadAnswersOnlyThePublishedRevisionOnceTheCallerMayReadIt() throws Exception {
    String id = createdValueConstraint("Exact revision fixture");
    markPublished(id);
    EXACT_READS.clear();

    HttpResponse<String> exact = send("GET", path(id) + "?exact_version=0.0.1", null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(200, exact.statusCode(), exact.body());
    JsonNode revision = JsonMapper.STRICT_MAPPER.readTree(exact.body());
    Assertions.assertEquals(id, revision.path("@id").asText());
    Assertions.assertEquals("0.0.1", revision.path("pav:version").asText());
    Assertions.assertEquals(List.of(id), EXACT_READS, "the selector reaches the artifact server's exact lookup");
    String tag = exact.headers().firstValue("ETag").orElseThrow();
    Assertions.assertEquals(304, sendWith("GET", path(id) + "?exact_version=0.0.1", ownerAuth,
        Map.of("Accept", JSON, "If-None-Match", tag)).statusCode());

    HttpResponse<String> yaml = send("GET", path(id) + "?exact_version=0.0.1", null, ownerAuth, null, null, YAML);
    Assertions.assertEquals(200, yaml.statusCode(), yaml.body());
    Assertions.assertTrue(yaml.headers().firstValue("Content-Type").orElse("").startsWith(YAML));
    Assertions.assertTrue(yaml.body().contains("0.0.1"), yaml.body());
    String yamlTag = yaml.headers().firstValue("ETag").orElseThrow();
    Assertions.assertNotEquals(tag, yamlTag, "each representation has its own validator");
    Assertions.assertEquals(304, sendWith("GET", path(id) + "?exact_version=0.0.1", ownerAuth,
        Map.of("Accept", YAML, "If-None-Match", yamlTag)).statusCode());
    String plainPath = path(id) + "?exact_version=0.0.1&format=json";
    HttpResponse<String> plain = sendWith("GET", plainPath, ownerAuth,
        Map.of("Accept", YAML, "If-None-Match", tag));
    Assertions.assertEquals(200, plain.statusCode());
    Assertions.assertEquals(new org.metadatacenter.model.trimmer.JsonLdDocument(revision).asJson(),
        JsonMapper.STRICT_MAPPER.readTree(plain.body()));
    String plainTag = plain.headers().firstValue("ETag").orElseThrow();
    Assertions.assertEquals(tag.replaceAll("\"$", "-json\""), plainTag);
    Assertions.assertEquals(304, sendWith("GET", plainPath, ownerAuth,
        Map.of("Accept", JSON, "If-None-Match", plainTag)).statusCode());
    HttpResponse<String> explicitYaml = send("GET", path(id) + "?exact_version=0.0.1&format=yaml", null,
        ownerAuth, null, null, JSON);
    Assertions.assertEquals("application/yaml", explicitYaml.headers().firstValue("Content-Type").orElseThrow());
    Assertions.assertEquals(yamlTag, explicitYaml.headers().firstValue("ETag").orElseThrow());
    Assertions.assertEquals(406, send("GET", path(id) + "?exact_version=0.0.1&format=rdf-nquad", null, ownerAuth,
        null, null, JSON).statusCode());
    Assertions.assertEquals(400, send("GET", path(id) + "?exact_version=0.0.1&format=bogus", null, ownerAuth,
        null, null, JSON).statusCode());

    String draft = createdValueConstraint("Exact draft fixture");
    HttpResponse<String> missing = send("GET", path(id) + "?exact_version=9.8.7", null, ownerAuth, null, null, JSON);
    assertRefused(missing, 404, "valueConstraintNotFound");
    for (String query : List.of("exact_version=", "exact_version=%20", "exact_version=0.0.1&exact_version=0.0.1",
        "exact_version=0.0.1&version=1.0.0", "exact_version=latest", "exact_version=0.0")) {
      HttpResponse<String> refused = send("GET", path(id) + "?" + query, null, ownerAuth, null, null, JSON);
      assertRefused(refused, 404, "valueConstraintNotFound");
      Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(missing.body()).path("message"),
          JsonMapper.STRICT_MAPPER.readTree(refused.body()).path("message"), query + " is refused as a missing version is");
    }
    assertRefused(send("GET", path(draft) + "?exact_version=0.0.1", null, ownerAuth, null, null, JSON), 404,
        "valueConstraintNotFound");

    // Authorization comes first: a caller who may not read the value constraint learns nothing from the selector.
    int strangerPlain = send("GET", path(id), null, strangerAuth, null, null, JSON).statusCode();
    Assertions.assertNotEquals(200, strangerPlain);
    for (String query : List.of("?exact_version=0.0.1", "?exact_version=9.8.7", "?exact_version=")) {
      Assertions.assertEquals(strangerPlain, send("GET", path(id) + query, null, strangerAuth, null, null, JSON)
          .statusCode(), query);
      Assertions.assertEquals(401, send("GET", path(id) + query, null, null, null, null, JSON).statusCode(), query);
    }
  }

  // The composition switch

  /**
   * With composition disabled, a create, a replacement, a successor, a publication and a standalone validation of a
   * definition stating a reference, an intersection or an exclusion are refused with 403 compositionDisabled before
   * the artifact server is asked. Flat definitions are still written and validated, and every definition is read.
   */
  @Test
  public void withCompositionDisabledCompositeDefinitionsAreRefusedAndFlatOnesAndReadsWork() throws Exception {
    Assertions.assertTrue(cedarConfig.getValueConstraintFeatures().isComposition(), "composition is on by default");
    String target = ownersPublished("Composition target", classes("9000211"));
    String storedComposite = ownersPublished("Stored composite", list(reference(target, "1.0.0")));
    ObjectNode referencing = composed("Refers while disabled", list(reference(target, "1.0.0")));
    ObjectNode intersecting = composed("Intersects while disabled",
        list(intersection(classOperand("9000212"), classOperand("9000213"))));
    ObjectNode excluding = composed("Excludes while disabled", classes("9000214"));
    ((ObjectNode) excluding.get("_valueConstraints")).set("exclude", classes("9000215"));
    String draft = createdValueConstraint("Flat draft while disabled");
    String compositeDraft = createdValueConstraint("Composite draft while disabled");
    ((ObjectNode) storedDocument(compositeDraft).putObject("_valueConstraints").put("datatype", "iri"))
        .set("values", list(reference(target, "1.0.0")));
    REVISION_OF.compute(compositeDraft, (key, old) -> old + 1);

    composition(false);
    int writes = WRITES.size();
    int validations = VALIDATIONS.size();
    for (ObjectNode body : List.of(referencing, intersecting, excluding)) {
      HttpResponse<String> refused = send("POST", "/value-constraints", json(body), ownerAuth, null, JSON, JSON);
      assertRefused(refused, 403, "valueConstraintNotCreated");
      Assertions.assertEquals("compositionDisabled", reason(refused));
      HttpResponse<String> notValidated = send("POST", "/artifact-validations/value-constraint", json(body), ownerAuth,
          null, JSON, JSON);
      Assertions.assertEquals(403, notValidated.statusCode(), notValidated.body());
      Assertions.assertEquals("compositionDisabled", reason(notValidated));
    }
    ObjectNode replacement = referencing.deepCopy().put("@id", draft);
    HttpResponse<String> replaced = send("PUT", path(draft), json(replacement), ownerAuth, etagOf(draft), JSON, JSON);
    assertRefused(replaced, 403, "valueConstraintNotUpdated");
    Assertions.assertEquals("compositionDisabled", reason(replaced));
    HttpResponse<String> published = send("PATCH", path(compositeDraft) + "/publication", "{\"newVersion\": \"1.0.0\"}",
        ownerAuth, etagOf(compositeDraft), JSON, JSON);
    assertRefused(published, 403, "valueConstraintNotUpdated");
    Assertions.assertEquals("compositionDisabled", reason(published));
    HttpResponse<String> successor = send("POST", "/command/create-draft-artifact", draftCommand(storedComposite,
        "1.1.0"), ownerAuth, null, JSON, JSON);
    assertRefused(successor, 403, "valueConstraintNotCreated");
    Assertions.assertEquals("compositionDisabled", reason(successor));
    Assertions.assertEquals(writes, WRITES.size(), "a refused composite write reached the artifact server: " + WRITES);
    Assertions.assertEquals(validations, VALIDATIONS.size(), "a refused validation reached the artifact server");

    Assertions.assertEquals(200, send("GET", path(storedComposite), null, ownerAuth, null, null, JSON).statusCode(),
        "a stored composite definition is still read");
    Assertions.assertEquals(201, send("POST", "/value-constraints", json(minimalJson("Flat while disabled")),
        ownerAuth, null, JSON, JSON).statusCode());
    Assertions.assertEquals(200, send("POST", "/artifact-validations/value-constraint",
        json(minimalJson("Flat validation")), ownerAuth, null, JSON, JSON).statusCode());
    Assertions.assertEquals(validations + 1, VALIDATIONS.size());
  }

  // Standalone validation

  /**
   * The validation command runs the dependency checks a create runs before it forwards a value constraint, so a
   * definition it reports as saveable is one a create would store. It writes nothing to either store.
   */
  @Test
  public void standaloneValidationRunsTheDependencyChecksOfACreateWithoutWriting() throws Exception {
    String readable = ownersPublished("Validation target", classes("9000221"));
    String hidden = strangersPublished("Validation private target", classes("9000222"));
    String draft = createdValueConstraint("Validation draft target");
    String missing = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    int writes = WRITES.size();
    int stored = STORED.size();
    int validations = VALIDATIONS.size();

    HttpResponse<String> accepted = validate(composed("Validates", list(intersection(classOperand("9000223"),
        reference(readable, "1.0.0")))));
    Assertions.assertEquals(200, accepted.statusCode(), accepted.body());
    Assertions.assertEquals(validations + 1, VALIDATIONS.size(), "a definition whose references resolve is judged");
    Assertions.assertEquals(readable, VALIDATIONS.get(VALIDATIONS.size() - 1)
        .at("/_valueConstraints/values/0/of/1/id").asText());

    HttpResponse<String> privateTarget = validate(composed("Refers to a private target", list(reference(hidden, "1.0.0"))));
    HttpResponse<String> missingTarget = validate(composed("Refers to a private target", list(reference(missing, "1.0.0"))));
    for (HttpResponse<String> refused : List.of(privateTarget, missingTarget)) {
      assertRefused(refused, 403, "contentNotValid");
      Assertions.assertEquals("dependency-unavailable", reason(refused), refused.body());
      Assertions.assertFalse(refused.body().contains(hidden), "the refusal names the hidden revision");
    }
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree(missingTarget.body()),
        JsonMapper.STRICT_MAPPER.readTree(privateTarget.body()), "a private revision is refused as a missing one is");
    HttpResponse<String> toDraft = validate(composed("Refers to a draft", list(reference(draft, "0.0.1"))));
    assertRefused(toDraft, 400, "contentNotValid");
    Assertions.assertEquals("not-published", reason(toDraft));
    HttpResponse<String> mismatch = validate(composed("Refers to another version", list(reference(readable, "2.0.0"))));
    assertRefused(mismatch, 400, "contentNotValid");
    Assertions.assertEquals("version-mismatch", reason(mismatch));

    Assertions.assertEquals(validations + 1, VALIDATIONS.size(), "a refused definition reached the validator");
    Assertions.assertEquals(writes, WRITES.size(), "validation wrote to the artifact server: " + WRITES);
    Assertions.assertEquals(stored, STORED.size());
  }

  @Test
  public void aGraphBackedConstraintListingReturnsAFollowableNextLink() throws Exception {
    createdValueConstraint("First paging fixture");
    createdValueConstraint("Second paging fixture");
    String first = "/search-deep?resource_types=value-constraint&version=all&limit=1&continuation=start";
    var page = send("GET", first, null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(200, page.statusCode(), page.body());
    JsonNode listing = JsonMapper.STRICT_MAPPER.readTree(page.body());
    URI next = URI.create(listing.path("paging").path("next").asText());
    Assertions.assertEquals("/search-deep", next.getPath());
    Assertions.assertFalse(next.getRawQuery().contains("continuation="));
    var following = send("GET", next.getPath() + "?" + next.getRawQuery(), null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(200, following.statusCode(), following.body());
    JsonNode second = JsonMapper.STRICT_MAPPER.readTree(following.body());
    Assertions.assertEquals(1, second.path("currentOffset").asInt());
    Assertions.assertEquals(1, second.path("resources").size());
    Assertions.assertNotEquals(listing.at("/resources/0/@id"), second.at("/resources/0/@id"));
  }

  /** A malformed datatype filter, or one combined with a selector it can not narrow, is refused before searching. */
  @Test
  public void aSearchDatatypeFilterIsValidatedBeforeTheIndexIsAsked() throws Exception {
    for (String route : List.of("/search", "/search-deep")) {
      for (String query : List.of("?q=specimen&datatype=xsd:", "?q=specimen&datatype=", "?q=specimen&datatype=iri,",
          "?id=" + encode(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD))
              + "&datatype=iri", "?mode=special-folders&datatype=iri")) {
        HttpResponse<String> refused = send("GET", route + query, null, ownerAuth, null, null, JSON);
        Assertions.assertEquals(400, refused.statusCode(), route + query + ": " + refused.body());
      }
    }
  }

  private static HttpResponse<String> validate(ObjectNode body) throws Exception {
    return send("POST", "/artifact-validations/value-constraint", json(body), ownerAuth, null, JSON, JSON);
  }

  // Reverse references

  /**
   * The references of a value constraint are authorized and described in one batch: every readable referrer is
   * listed with its metadata, and every referrer the caller can not read, or the graph does not hold, is only
   * counted. Nothing of an unreadable referrer is disclosed.
   */
  @Test
  public void referencesAreAuthorizedAndDescribedInOneBatchWithoutDisclosingTheRest() throws Exception {
    String id = createdValueConstraint("Batched references");
    List<String> readable = new java.util.ArrayList<>();
    for (int i = 0; i < 6; i++) {
      String field = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD);
      var node = new org.metadatacenter.model.folderserver.basic.FolderServerField();
      node.setId(field);
      node.setName("Readable referrer " + i);
      node.setVersion("1.0." + i);
      node.setPublicationStatus(i % 2 == 0 ? "bibo:published" : "bibo:draft");
      Assertions.assertNotNull(ownerFolderSession.createResourceAsChildOfId(node, homeFolderId));
      readable.add(field);
    }
    List<String> hidden = List.of(strangersPublished("Hidden referrer one", classes("9000241")),
        strangersPublished("Hidden referrer two", classes("9000242")));
    List<String> absent = List.of(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE),
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.ELEMENT));
    List<String> all = new java.util.ArrayList<>();
    all.addAll(readable);
    all.addAll(hidden);
    all.addAll(absent);
    java.util.Collections.sort(all);
    REFERENCES.put(id, all);

    HttpResponse<String> response = send("GET", path(id) + "/references", null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode answer = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertEquals(all.size(), answer.path("totalCount").asInt());
    Assertions.assertEquals(hidden.size() + absent.size(), answer.path("restrictedCount").asInt());
    List<String> listed = new java.util.ArrayList<>();
    answer.path("references").forEach(reference -> listed.add(reference.path("@id").asText()));
    Assertions.assertEquals(all.stream().filter(readable::contains).toList(), listed, "in the inventory's order");
    for (JsonNode reference : answer.path("references")) {
      int i = readable.indexOf(reference.path("@id").asText());
      Assertions.assertEquals("field", reference.path("resourceType").asText());
      Assertions.assertEquals("Readable referrer " + i, reference.path("schema:name").asText());
      Assertions.assertEquals("1.0." + i, reference.path("pav:version").asText());
      Assertions.assertEquals(i % 2 == 0 ? "bibo:published" : "bibo:draft", reference.path("bibo:status").asText());
    }
    for (String undisclosed : List.of(hidden.get(0), hidden.get(1), absent.get(0), absent.get(1), "Hidden referrer")) {
      Assertions.assertFalse(response.body().contains(undisclosed), undisclosed + " leaked");
    }
    Assertions.assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
  }

  // The OpenAPI response contract

  /**
   * Real value-constraint responses satisfy the schemas the generated OpenAPI document gives them: a draft, a
   * published revision read whole and by its exact version, and a composed definition, with their details and
   * reports. The composed definition does not satisfy the schema-artifact schema value constraints used to be
   * documented with.
   */
  @Test
  public void valueConstraintResponsesSatisfyTheOpenApiContract() throws Exception {
    OpenApiResponseContract contract = OpenApiResponseContract.ofService(getClass());
    contract.assertEveryResponseSchemaCompiles();
    String draft = createdValueConstraint("Contract draft");
    String leaf = ownersPublished("Contract leaf", classes("9000231"));
    String composite = ownersPublished("Contract composite",
        list(intersection(classOperand("9000232"), reference(leaf, "1.0.0"))));
    ((ObjectNode) storedDocument(composite).get("_valueConstraints")).set("exclude", classes("9000233"));
    for (String id : List.of(draft, leaf, composite)) {
      withStoredProvenance(id);
      JsonNode read = readJson("GET", path(id), 200);
      contract.assertSatisfied("get", "/value-constraints/{id}", 200, read);
      contract.assertSatisfied("get", "/value-constraints/{id}/details", 200,
          readJson("GET", path(id) + "/details", 200));
      contract.assertSatisfied("get", "/value-constraints/{id}/report", 200,
          readJson("GET", path(id) + "/report", 200));
    }
    contract.assertSatisfied("get", "/value-constraints/{id}", 200,
        readJson("GET", path(leaf) + "?exact_version=1.0.0", 200));
    Assertions.assertNotNull(contract.componentProblem("SchemaArtifactDocument", readJson("GET", path(composite), 200)),
        "a value constraint is not a schema artifact, and the schema-artifact schema refuses it");
  }

  /** The details and the report of every versioned kind satisfy the shared schemas, which now compile. */
  @Test
  public void detailsAndReportsOfEveryVersionedKindSatisfyTheOpenApiContract() throws Exception {
    OpenApiResponseContract contract = OpenApiResponseContract.ofService(getClass());
    for (CedarResourceType kind : List.of(CedarResourceType.TEMPLATE, CedarResourceType.ELEMENT,
        CedarResourceType.FIELD, CedarResourceType.VALUE_CONSTRAINT)) {
      String id = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(kind);
      var node = org.metadatacenter.model.GraphDbObjectBuilder.forResourceType(kind,
          org.metadatacenter.id.CedarUntypedSchemaArtifactId.build(id), "Contract " + kind.getValue(),
          "Details and report fixture", null, org.metadatacenter.model.ResourceVersion.forValue("1.0.0"),
          org.metadatacenter.model.BiboStatus.PUBLISHED);
      if (node instanceof org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact schemaArtifact) {
        schemaArtifact.setLatestVersion(true);
        schemaArtifact.setLatestDraftVersion(false);
        schemaArtifact.setLatestPublishedVersion(true);
      }
      Assertions.assertNotNull(ownerFolderSession.createResourceAsChildOfId(node, homeFolderId));
      String route = "/" + kind.getPrefix() + "/" + encode(id);
      contract.assertSatisfied("get", "/" + kind.getPrefix() + "/{id}/details", 200,
          readJson("GET", route + "/details", 200));
      contract.assertSatisfied("get", "/" + kind.getPrefix() + "/{id}/report", 200,
          readJson("GET", route + "/report", 200));
    }
  }

  /** The provenance the artifact server stamps on every stored document, which this stub does not. */
  private static void withStoredProvenance(String id) {
    String user = TestAuthUtil.getTestUser1(cedarConfig).getId();
    storedDocument(id).put("pav:createdOn", "2026-12-19T10:00:00-08:00").put("pav:createdBy", user)
        .put("pav:lastUpdatedOn", "2026-12-19T10:00:00-08:00").put("oslc:modifiedBy", user);
  }

  private static JsonNode readJson(String method, String path, int status) throws Exception {
    HttpResponse<String> response = send(method, path, null, ownerAuth, null, null, JSON);
    Assertions.assertEquals(status, response.statusCode(), path + ": " + response.body());
    return JsonMapper.STRICT_MAPPER.readTree(response.body());
  }

  private static HttpResponse<String> sendWith(String method, String path, @Nullable String auth,
                                               Map<String, String> headers) throws Exception {
    String requestId = UUID.randomUUID().toString();
    REQUEST_IDS.add(requestId);
    HttpRequest.Builder request = HttpRequest.newBuilder()
        .header(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY, requestId)
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path));
    if (auth != null) {
      request.header("Authorization", auth);
    }
    headers.forEach(request::header);
    request.method(method, HttpRequest.BodyPublishers.noBody());
    return TestHttpClient.send(request.build());
  }

  // Composition fixtures

  private static String reason(HttpResponse<String> answer) throws IOException {
    return JsonMapper.STRICT_MAPPER.readTree(answer.body()).path("errorReasonKey").asText();
  }

  private static ObjectNode classOperand(String code) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "class").put("sourceAcronym", "CL")
        .put("termIri", "http://purl.obolibrary.org/obo/CL_" + code).put("termType", "class")
        .put("termLabel", "cell " + code);
  }

  private static com.fasterxml.jackson.databind.node.ArrayNode classes(String... codes) {
    var values = JsonMapper.STRICT_MAPPER.createArrayNode();
    for (String code : codes) values.add(classOperand(code));
    return values;
  }

  private static ObjectNode reference(String id, String version) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "reference").put("id", id).put("version", version);
  }

  private static ObjectNode intersection(ObjectNode... operands) {
    ObjectNode intersection = JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "intersection");
    var of = intersection.putArray("of");
    for (ObjectNode operand : operands) of.add(operand);
    return intersection;
  }

  private static com.fasterxml.jackson.databind.node.ArrayNode list(ObjectNode... operands) {
    var values = JsonMapper.STRICT_MAPPER.createArrayNode();
    for (ObjectNode operand : operands) values.add(operand);
    return values;
  }

  /** A create body with coded rules. */
  private static ObjectNode composed(String name, com.fasterxml.jackson.databind.node.ArrayNode values) {
    ObjectNode document = minimalJson(name);
    document.putObject("_valueConstraints").put("datatype", "iri").set("values", values);
    return document;
  }

  private static String ownersPublished(String name, com.fasterxml.jackson.databind.node.ArrayNode values) {
    return ownersPublished(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT),
        name, values);
  }

  private static String ownersPublished(String id, String name, com.fasterxml.jackson.databind.node.ArrayNode values) {
    return published(ownerFolderSession, homeFolderId, id, name, values);
  }

  /** A published definition only its owner, the other test user, may read. */
  private static String strangersPublished(String name, com.fasterxml.jackson.databind.node.ArrayNode values)
      throws Exception {
    FolderServiceSession stranger = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser2(cedarConfig)));
    return published(stranger, stranger.findHomeFolderOf().getResourceId(),
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT), name, values);
  }

  /** A published coded definition at 1.0.0 in both stores. */
  private static String published(FolderServiceSession session, CedarFolderId folder, String id, String name,
                                  com.fasterxml.jackson.databind.node.ArrayNode values) {
    ObjectNode document = composed(name, values);
    document.put("@id", id).put("pav:version", "1.0.0").put("bibo:status", "bibo:published");
    store(id, document);
    var node = org.metadatacenter.model.GraphDbObjectBuilder.forResourceType(CedarResourceType.VALUE_CONSTRAINT,
        CedarValueConstraintId.build(id), name, "Composition fixture", null,
        org.metadatacenter.model.ResourceVersion.forValue("1.0.0"), org.metadatacenter.model.BiboStatus.PUBLISHED);
    if (node instanceof org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact schemaArtifact) {
      schemaArtifact.setLatestVersion(true);
      schemaArtifact.setLatestDraftVersion(false);
      schemaArtifact.setLatestPublishedVersion(true);
    }
    Assertions.assertNotNull(session.createResourceAsChildOfId(node, folder), "the fixture was not registered");
    return id;
  }

  // Fixtures

  private static final String JSON = "application/json";
  private static final String YAML = "application/yaml";
  private static final String MERGE_PATCH = "application/merge-patch+json";

  /** Creates a draft through the API with writes enabled for the call, then restores the switch. */
  private static String createdValueConstraint(String name) throws Exception {
    boolean before = cedarConfig.getValueConstraintFeatures().isDefinitionWrites();
    definitionWrites(true);
    try {
      HttpResponse<String> created = send("POST", "/value-constraints", json(minimalJson(name)), ownerAuth, null, JSON, JSON);
      Assertions.assertEquals(201, created.statusCode(), created.body());
      return JsonMapper.STRICT_MAPPER.readTree(created.body()).path("@id").asText();
    } finally {
      definitionWrites(before);
    }
  }

  private static ObjectNode minimalJson(String name) {
    try {
      String json = org.metadatacenter.util.artifact.ArtifactYamlTranscoder.yamlToJsonString("""
          type: value-constraint
          name: Specimen identifier
          description: Study specimen codes begin with SP-.
          datatype: xsd:string
          minLength: 6
          maxLength: 16
          regex: '^SP-[A-Z0-9]+$'
          """, CedarResourceType.VALUE_CONSTRAINT);
      ObjectNode document = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(json);
      return document.put("schema:name", name);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  /** Records publication in both stores, as the publication command would, without going through it. */
  private static void markPublished(String id) {
    ownerFolderSession.updateArtifactById(CedarValueConstraintId.build(id), CedarResourceType.VALUE_CONSTRAINT,
        Map.of(NodeProperty.PUBLICATION_STATUS, "bibo:published", NodeProperty.VERSION, "0.0.1"));
    storedDocument(id).put("bibo:status", "bibo:published");
  }

  private static String draftCommand(String id, String newVersion) {
    return "{\"@id\": \"" + id + "\", \"newVersion\": \"" + newVersion + "\", \"folderId\": \"" + homeFolderId.getId()
        + "\", \"propagateSharing\": false}";
  }

  private static String etagOf(String id) {
    return "\"" + REVISION_OF.get(id) + "\"";
  }

  /** The stored document, its revision and the graph's record of its name and status. */
  private static ObjectNode storedDocument(String id) {
    return Objects.requireNonNull(STORED.get(id), () -> "Expected a stored definition for " + id);
  }

  private static String storedState(String id) {
    var node = ownerFolderSession.findArtifactById(CedarValueConstraintId.build(id));
    return REVISION_OF.get(id) + " " + storedDocument(id) + " " + node.getName();
  }

  private static void assertRefused(HttpResponse<String> answer, int status, String errorKey) throws IOException {
    Assertions.assertEquals(status, answer.statusCode(), answer.body());
    Assertions.assertEquals(errorKey, JsonMapper.STRICT_MAPPER.readTree(answer.body()).path("errorKey").asText(), answer.body());
  }

  private static String path(String id) {
    return COLLECTION + encode(id);
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String json(JsonNode node) {
    return node.toString();
  }

  private static HttpResponse<String> send(String method, String path, @Nullable String body, @Nullable String auth,
      @Nullable String ifMatch, @Nullable String contentType, @Nullable String accept) throws Exception {
    String requestId = UUID.randomUUID().toString();
    REQUEST_IDS.add(requestId);
    HttpRequest.Builder request = HttpRequest.newBuilder()
        .header(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY, requestId)
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path));
    if (auth != null) {
      request.header("Authorization", auth);
    }
    if (ifMatch != null) {
      request.header("If-Match", ifMatch);
    }
    if (contentType != null) {
      request.header("Content-Type", contentType);
    }
    if (accept != null) {
      request.header("Accept", accept);
    }
    request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    return TestHttpClient.send(request.build());
  }

  @Test
  public void anUnrelatedRelayCannotMaskOrImpersonateACommandWrite() throws Exception {
    int before = WRITES.size();
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + artifactServer.getAddress().getPort()
        + "/templates")).POST(HttpRequest.BodyPublishers.noBody());
    Assertions.assertEquals(404, TestHttpClient.send(request.build()).statusCode());
    Assertions.assertEquals(before, WRITES.size());
    String requestId = UUID.randomUUID().toString();
    REQUEST_IDS.add(requestId);
    request.header(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY, requestId);
    Assertions.assertEquals(404, TestHttpClient.send(request.build()).statusCode());
    Assertions.assertEquals(List.of("POST /templates"), WRITES.subList(before, WRITES.size()));
  }

  // The stub artifact server

  private static void handleArtifactRequest(HttpExchange exchange) throws IOException {
    byte[] requestBody = exchange.getRequestBody().readAllBytes();
    String method = exchange.getRequestMethod();
    String path = exchange.getRequestURI().getPath();
    if ("POST".equals(method) && path.endsWith("/artifact-validations/value-constraint")) {
      // As the artifact server does: a validation stores nothing and answers its report.
      VALIDATIONS.add(JsonMapper.STRICT_MAPPER.readTree(requestBody));
      respond(exchange, 200, JsonMapper.STRICT_MAPPER.readTree(
          "{\"validates\":\"true\",\"canSave\":true,\"isValid\":true,\"warnings\":[],\"errors\":[]}"), null);
      return;
    }
    if (!path.startsWith(COLLECTION.substring(0, COLLECTION.length() - 1))) {
      // A reused fork can relay pending writes to other collections from earlier suites.
      // Keep cross-collection writes from our requests, and count every constraint write below
      // even if a bug dropped its request ID.
      String requestId = exchange.getRequestHeaders().getFirst(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY);
      if (!"GET".equals(method) && requestId != null && REQUEST_IDS.contains(requestId)) {
        WRITES.add(method + " " + path);
      }
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
      return;
    }
    String named = path.length() > COLLECTION.length() ? path.substring(COLLECTION.length()) : null;
    boolean referencesLookup = named != null && named.endsWith("/references");
    if (referencesLookup) {
      named = named.substring(0, named.length() - "/references".length());
    }
    String id = named == null ? null : cedarConfig.getLinkedDataUtil().resolveResourceId(
        CedarResourceType.VALUE_CONSTRAINT, URLDecoder.decode(named, StandardCharsets.UTF_8));
    String query = exchange.getRequestURI().getRawQuery();
    if (!"GET".equals(method)) {
      lastWriteQuery = query;
    }

    if ("POST".equals(method) && id == null) {
      WRITES.add("POST " + COLLECTION);
      ObjectNode created = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      lastWrittenBody = created.deepCopy();
      // As the artifact server does: a create naming a predecessor is a successor, accepted only with the
      // resource server's successor transition, and the transition is accepted only with a predecessor.
      boolean successor = "value_constraint_transition=successor".equals(query);
      if (created.hasNonNull("pav:previousVersion") != successor || (query != null && !successor)) {
        respondRefusal(exchange, 400, "A successor needs exactly the successor transition");
        return;
      }
      String minted = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
      created.put("@id", minted);
      if (!created.has("pav:version")) created.put("pav:version", "0.0.1");
      if (!created.has("bibo:status")) created.put("bibo:status", "bibo:draft");
      store(minted, created);
      respond(exchange, 201, created, minted);
      return;
    }
    if ("PUT".equals(method) && id != null) {
      WRITES.add("PUT " + id);
      ObjectNode replacement = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      lastWrittenBody = replacement.deepCopy();
      boolean creates = !STORED.containsKey(id);
      String ifMatch = exchange.getRequestHeaders().getFirst("If-Match");
      if ("value_constraint_transition=successor".equals(query)) {
        // As the artifact server does: a successor at a chosen identity only creates, names no revision, and
        // follows a predecessor that has no successor yet.
        String previous = replacement.path("pav:previousVersion").asText("");
        boolean taken = STORED.values().stream().anyMatch(stored -> previous.equals(
            stored.path("pav:previousVersion").asText(null)));
        if (ifMatch != null) {
          respondRefusal(exchange, 412, "A successor names no revision");
        } else if (!creates) {
          respondRefusal(exchange, 409, "The identifier already names an artifact");
        } else if (previous.isEmpty() || !id.equals(replacement.path("@id").asText())) {
          respondRefusal(exchange, 400, "A successor names its predecessor and its own identity");
        } else if (taken) {
          respondRefusal(exchange, 409, "The predecessor already has a successor");
        } else {
          store(id, replacement);
          respond(exchange, 201, replacement, id);
        }
        return;
      }
      if (!creates && ifMatch != null && !matches(ifMatch, Objects.requireNonNull(REVISION_OF.get(id)))) {
        respondRefusal(exchange, 412, "The document has moved on");
        return;
      }
      if (creates && ifMatch != null) {
        respondRefusal(exchange, 412, "Nothing is stored at this identifier");
        return;
      }
      store(id, replacement);
      respond(exchange, creates ? 201 : 200, replacement, creates ? id : null);
      return;
    }
    if ("GET".equals(method) && referencesLookup && id != null && STORED.containsKey(id)) {
      ObjectNode body = JsonMapper.STRICT_MAPPER.createObjectNode();
      var refs = body.putArray("references");
      for (String ref : REFERENCES.getOrDefault(id, List.of())) {
        refs.add(ref);
      }
      respond(exchange, 200, body, null);
      return;
    }
    String exactVersion = query != null && query.startsWith("exact_version=")
        ? URLDecoder.decode(query.substring("exact_version=".length()), StandardCharsets.UTF_8) : null;
    if ("GET".equals(method) && id != null && exactVersion != null) {
      // As the artifact server does: only the published revision at exactly that version.
      EXACT_READS.add(id);
      ObjectNode stored = STORED.get(id);
      if (stored != null && "bibo:published".equals(stored.path("bibo:status").asText())
          && exactVersion.equals(stored.path("pav:version").asText())) {
        respond(exchange, 200, stored, null);
      } else {
        exchange.sendResponseHeaders(404, -1);
        exchange.close();
      }
      return;
    }
    if ("GET".equals(method) && id != null && STORED.containsKey(id)) {
      respond(exchange, 200, storedDocument(id), null);
      return;
    }
    if ("DELETE".equals(method) && id != null && IN_USE.contains(id)) {
      respondRefusal(exchange, 409, "The value constraint is referenced and can not be deleted");
      return;
    }
    if ("DELETE".equals(method)) {
      WRITES.add("DELETE " + id);
      exchange.sendResponseHeaders(204, -1);
      exchange.close();
      return;
    }
    exchange.sendResponseHeaders(404, -1);
    exchange.close();
  }

  /** Whether an If-Match names the revision, as a bare tag or one with a representation suffix. */
  private static boolean matches(String ifMatch, int revision) {
    return "*".equals(ifMatch.trim()) || ifMatch.contains("\"" + revision + "\"") || ifMatch.contains("\"" + revision + "-");
  }

  private static void store(String id, ObjectNode document) {
    STORED.put(id, document);
    REVISION_OF.put(id, REVISIONS.incrementAndGet());
  }

  private static void respond(HttpExchange exchange, int status, JsonNode body, @Nullable String location) throws IOException {
    byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    Integer revision = REVISION_OF.get(body.path("@id").asText());
    exchange.getResponseHeaders().set("ETag", "\"" + (revision != null ? revision : REVISIONS.incrementAndGet()) + "\"");
    if (location != null) {
      exchange.getResponseHeaders().set("Location", location);
    }
    exchange.sendResponseHeaders(status, payload.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(payload);
    }
  }

  private static void respondRefusal(HttpExchange exchange, int status, String message) throws IOException {
    ObjectNode refusal = JsonMapper.STRICT_MAPPER.createObjectNode();
    refusal.put("message", message);
    refusal.put("statusCode", status);
    byte[] payload = refusal.toString().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, payload.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(payload);
    }
  }
}
