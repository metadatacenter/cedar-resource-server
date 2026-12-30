package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.metadatacenter.artifacts.model.core.TemplateSchemaArtifact;
import org.metadatacenter.artifacts.model.core.TextField;
import org.metadatacenter.artifacts.model.core.Version;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.constant.CedarHeaderParameters;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.basic.FolderServerInstance;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerTemplate;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.neo4j.Neo4jConfig;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUser;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionUserPermissionPair;
import org.metadatacenter.server.security.model.permission.resource.ResourcePermissionsRequest;
import org.metadatacenter.server.security.model.permission.resource.ResourceRole;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Failure classification tests for template-version commands. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("integration")
public class CommandVersionResourceTest {

  private static final String TERMINOLOGY_VERSION_ID = "doid-version-hash";
  private static final String UNRESOLVED_ONTOLOGY = "UNRESOLVED";
  private static final String EFO_TERM = "http://www.ebi.ac.uk/efo/EFO_0001794";
  private static final String CCONT_VERSION_ID = "ccont-version-hash";

  public static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class,
          ResourceHelpers.resourceFilePath("test-config.yml"));

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  private static HttpServer artifactServer;
  private static HttpServer terminologyServer;
  private static CedarConfig cedarConfig;
  private static String authHeader;
  private static CedarTemplateId templateId;
  private static CedarTemplateId publishTemplateId;
  private static CedarTemplateId draftStatusMismatchTemplateId;
  private static CedarTemplateId failedPublishTemplateId;
  private static CedarTemplateId failedDraftSourceId;
  private static CedarTemplateId failedDraftTemplateId;
  private static CedarTemplateId deleteRetryTemplateId;
  private static CedarTemplateId versionRetrySourceId;
  private static CedarTemplateId versionRetryDraftId;
  private static CedarTemplateId failedCreateTemplateId;
  private static CedarFolderId homeFolderId;
  private static CedarFolderId failedCreateFolderId;
  private static CedarFolderId failedDraftFolderId;
  private static FolderServiceSession folderSession;
  private static ObjectNode storedTemplate;
  private static ObjectNode publishTemplateDocument;
  private static ObjectNode draftStatusMismatchDocument;
  private static ObjectNode failedPublishTemplateDocument;
  private static ObjectNode currentFailedPublishArtifact;
  private static ObjectNode currentVersionRetryArtifact;
  private static ObjectNode lastPublishedTemplate;
  private static ObjectNode currentUpdateArtifact;
  private static volatile boolean artifactServerReturnsContent;
  private static volatile boolean publishingArtifact;
  private static volatile boolean draftingFromDraft;
  private static volatile boolean failingDraft;
  private static volatile boolean retryingDelete;
  private static volatile boolean refusingDelete;
  private static volatile boolean retryingVersionCommands;
  private static volatile boolean failedDraftArtifactPresent;
  private static volatile boolean failingPublish;
  private static volatile boolean publishRollbackUsedReplacementEtag;
  private static volatile int terminologyRequests;
  private static volatile boolean updatingArtifact;
  private static volatile boolean rollbackUsedReplacementEtag;
  private static volatile boolean creatingArtifact;
  private static volatile boolean createdArtifactPresent;
  private static final AtomicInteger COMPENSATING_RESTORES = new AtomicInteger();
  private static final AtomicInteger COMPENSATING_PUBLISH_RESTORES = new AtomicInteger();
  private static final AtomicInteger COMPENSATING_DRAFT_DELETES = new AtomicInteger();
  /**
   * The global request id of every artifact DELETE the retried deletion's stub received. A relay resuming a
   * deletion another class left behind sends one with no id, so only the test's own command is counted.
   */
  private static final List<String> DELETE_RETRY_ARTIFACT_DELETES = new CopyOnWriteArrayList<>();
  private static final AtomicInteger VERSION_RETRY_PUBLISH_WRITES = new AtomicInteger();
  private static final AtomicInteger VERSION_RETRY_DRAFT_WRITES = new AtomicInteger();
  private static final AtomicInteger DRAFT_STATUS_GUARD_POSTS = new AtomicInteger();
  private static final AtomicInteger COMPENSATING_DELETES = new AtomicInteger();
  /**
   * The global request id of every request other than a read that the artifact server received. A write the
   * resource server makes while serving a request carries that request's id, and a background relay's write
   * carries none. The embedded graph is shared by every test class in a fork, so a relay can resume work
   * another class left behind and write here at any moment.
   */
  private static final List<String> ARTIFACT_WRITE_REQUESTS = new CopyOnWriteArrayList<>();
  /** The global request id of every command this class sent to the resource server, in order. */
  private static final List<String> SENT_REQUESTS = new CopyOnWriteArrayList<>();
  /**
   * When set, the one document the artifact server holds. A read answers it, and a PUT replaces it and
   * gives it the next ETag in the series "scripted-0", "scripted-1", and so on.
   */
  private static volatile ObjectNode scriptedDocument;
  /** The If-Match of each PUT the scripted document received, in order. */
  private static final List<String> SCRIPTED_PUT_CONDITIONS = new CopyOnWriteArrayList<>();

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    artifactServer.createContext("/", CommandVersionResourceTest::handleArtifactRequest);
    artifactServer.start();
    terminologyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    terminologyServer.createContext("/", CommandVersionResourceTest::handleTerminologyRequest);
    terminologyServer.start();

    EmbeddedCedarNeo4j.startAndRedirectEnvironment(Map.of(
        "CEDAR_RESOURCE_HTTP_PORT", "0",
        "CEDAR_RESOURCE_ADMIN_PORT", "0",
        "CEDAR_REDIS_PERSISTENT_PORT", "1",
        "CEDAR_ARTIFACT_SERVER_HOST", "127.0.0.1",
        "CEDAR_ARTIFACT_HTTP_PORT", Integer.toString(artifactServer.getAddress().getPort()),
        "CEDAR_TERMINOLOGY_SERVER_HOST", "127.0.0.1",
        "CEDAR_TERMINOLOGY_HTTP_PORT", Integer.toString(terminologyServer.getAddress().getPort()),
        "CEDAR_OPENSEARCH_HOST", "127.0.0.1",
        "CEDAR_OPENSEARCH_REST_PORT", "1"));

    SERVER.before();
    Map<String, String> environment = CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE);
    cedarConfig = CedarConfig.getInstance(environment);
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    authHeader = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);

    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        ClassScopedSearchPermissionServices.open(cedarConfig));

    CedarRequestContext userContext = CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig));
    folderSession = CedarDataServices.getInstance().getFolderServiceSession(userContext);
    homeFolderId = folderSession.findHomeFolderOf().getResourceId();
    failedCreateTemplateId = CedarTemplateId.build(
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    FolderServerFolder failedCreateFolder = new FolderServerFolder();
    failedCreateFolder.setName("Create compensation parent");
    failedCreateFolder.setDescription("Removed after the artifact write to make the graph create fail");
    failedCreateFolderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    Assertions.assertNotNull(
        folderSession.createFolderAsChildOfId(failedCreateFolder, homeFolderId, failedCreateFolderId));
    failedDraftTemplateId = CedarTemplateId.build(
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    FolderServerFolder failedDraftFolder = new FolderServerFolder();
    failedDraftFolder.setName("Draft compensation parent");
    failedDraftFolder.setDescription("Removed after the draft artifact write to make graph creation fail");
    failedDraftFolderId = cedarConfig.getLinkedDataUtil().buildNewLinkedDataIdObject(CedarFolderId.class);
    Assertions.assertNotNull(
        folderSession.createFolderAsChildOfId(failedDraftFolder, homeFolderId, failedDraftFolderId));

    FolderServerTemplate deleteRetryTemplate = new FolderServerTemplate();
    deleteRetryTemplate.setId(
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    deleteRetryTemplate.setName("Delete retry fixture");
    deleteRetryTemplate.setDescription("Its artifact is already absent when deletion resumes");
    deleteRetryTemplate.setVersion("1.0.0");
    deleteRetryTemplate.setPublicationStatus("bibo:draft");
    deleteRetryTemplate.setLatestVersion(true);
    deleteRetryTemplate.setLatestDraftVersion(true);
    deleteRetryTemplate.setLatestPublishedVersion(false);
    FolderServerArtifact createdDeleteRetryTemplate =
        folderSession.createResourceAsChildOfId(deleteRetryTemplate, homeFolderId);
    Assertions.assertNotNull(createdDeleteRetryTemplate);
    deleteRetryTemplateId = CedarTemplateId.build(createdDeleteRetryTemplate.getId());

    FolderServerTemplate versionRetrySource = new FolderServerTemplate();
    versionRetrySource.setId(
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    versionRetrySource.setName("Version retry fixture");
    versionRetrySource.setDescription("Publish and draft retries must not duplicate this chain");
    versionRetrySource.setVersion("1.0.0");
    versionRetrySource.setPublicationStatus("bibo:draft");
    versionRetrySource.setLatestVersion(true);
    versionRetrySource.setLatestDraftVersion(true);
    versionRetrySource.setLatestPublishedVersion(false);
    FolderServerArtifact createdVersionRetrySource =
        folderSession.createResourceAsChildOfId(versionRetrySource, homeFolderId);
    Assertions.assertNotNull(createdVersionRetrySource);
    versionRetrySourceId = CedarTemplateId.build(createdVersionRetrySource.getId());
    versionRetryDraftId = CedarTemplateId.build(
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));

    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName("Version check fixture");
    template.setDescription("Template with an instance, so update checking compares the models");
    template.setVersion("0.0.1");
    template.setPublicationStatus("bibo:draft");
    template.setLatestVersion(true);
    template.setLatestDraftVersion(true);
    template.setLatestPublishedVersion(false);
    FolderServerArtifact createdTemplate = folderSession.createResourceAsChildOfId(template, homeFolderId);
    Assertions.assertNotNull(createdTemplate);
    templateId = CedarTemplateId.build(createdTemplate.getId());

    FolderServerTemplate publishTemplate = new FolderServerTemplate();
    publishTemplate.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    publishTemplate.setName("Freeze-on-publish fixture");
    publishTemplate.setDescription("Uses the configured terminology service when publishing");
    publishTemplate.setVersion("1.0.0");
    publishTemplate.setPublicationStatus("bibo:draft");
    publishTemplate.setLatestVersion(true);
    publishTemplate.setLatestDraftVersion(true);
    publishTemplate.setLatestPublishedVersion(false);
    FolderServerArtifact createdPublishTemplate =
        folderSession.createResourceAsChildOfId(publishTemplate, homeFolderId);
    Assertions.assertNotNull(createdPublishTemplate);
    publishTemplateId = CedarTemplateId.build(createdPublishTemplate.getId());

    FolderServerTemplate draftStatusMismatchTemplate = new FolderServerTemplate();
    draftStatusMismatchTemplate.setId(
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    draftStatusMismatchTemplate.setName("Draft status guard fixture");
    draftStatusMismatchTemplate.setDescription("Graph allows drafting, but content is still a draft");
    draftStatusMismatchTemplate.setVersion("1.0.0");
    draftStatusMismatchTemplate.setPublicationStatus("bibo:published");
    draftStatusMismatchTemplate.setLatestVersion(true);
    draftStatusMismatchTemplate.setLatestDraftVersion(false);
    draftStatusMismatchTemplate.setLatestPublishedVersion(true);
    FolderServerArtifact createdDraftStatusMismatchTemplate =
        folderSession.createResourceAsChildOfId(draftStatusMismatchTemplate, homeFolderId);
    Assertions.assertNotNull(createdDraftStatusMismatchTemplate);
    draftStatusMismatchTemplateId = CedarTemplateId.build(createdDraftStatusMismatchTemplate.getId());

    FolderServerTemplate failedPublishTemplate = new FolderServerTemplate();
    failedPublishTemplate.setId(
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    failedPublishTemplate.setName("Publish compensation fixture");
    failedPublishTemplate.setDescription("Removed from the graph after its publish write");
    failedPublishTemplate.setVersion("1.0.0");
    failedPublishTemplate.setPublicationStatus("bibo:draft");
    failedPublishTemplate.setLatestVersion(true);
    failedPublishTemplate.setLatestDraftVersion(true);
    failedPublishTemplate.setLatestPublishedVersion(false);
    FolderServerArtifact createdFailedPublishTemplate =
        folderSession.createResourceAsChildOfId(failedPublishTemplate, homeFolderId);
    Assertions.assertNotNull(createdFailedPublishTemplate);
    failedPublishTemplateId = CedarTemplateId.build(createdFailedPublishTemplate.getId());
    FolderServerTemplate draftSource = new FolderServerTemplate();
    draftSource.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    draftSource.setName("Draft compensation source");
    draftSource.setVersion("1.0.0");
    draftSource.setPublicationStatus("bibo:published");
    draftSource.setLatestVersion(true);
    draftSource.setLatestDraftVersion(false);
    draftSource.setLatestPublishedVersion(true);
    failedDraftSourceId = CedarTemplateId.build(folderSession.createResourceAsChildOfId(draftSource,homeFolderId).getId());


    FolderServerInstance instance = new FolderServerInstance();
    instance.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.INSTANCE));
    instance.setName("Version check instance");
    instance.setDescription("Forces check-update-template to compare definitions");
    instance.setIsBasedOn(templateId);
    Assertions.assertNotNull(folderSession.createResourceAsChildOfId(instance, homeFolderId));
    Assertions.assertEquals(1, folderSession.getNumberOfInstances(templateId));

    storedTemplate = new JsonArtifactRenderer().renderTemplateSchemaArtifact(
        TemplateSchemaArtifact.builder()
            .withJsonLdId(URI.create(templateId.getId()))
            .withName("Version check fixture")
            .build());
    publishTemplateDocument = storedTemplate.deepCopy();
    publishTemplateDocument.put("@id", publishTemplateId.getId());
    publishTemplateDocument.put("schema:name", "Freeze-on-publish fixture");
    publishTemplateDocument.put("pav:version", "1.0.0");
    publishTemplateDocument.put("bibo:status", "bibo:draft");
    var publishOntologies = publishTemplateDocument.putObject("_valueConstraints")
        .putArray("ontologies");
    publishOntologies.addObject().put("acronym", "DOID");
    publishOntologies.addObject().put("acronym", "GAZ");
    draftStatusMismatchDocument = publishTemplateDocument.deepCopy();
    draftStatusMismatchDocument.put("@id", draftStatusMismatchTemplateId.getId());
    draftStatusMismatchDocument.put("schema:name", "Draft status guard fixture");
    draftStatusMismatchDocument.put("bibo:status", "bibo:draft");
    failedPublishTemplateDocument = publishTemplateDocument.deepCopy();
    failedPublishTemplateDocument.put("@id", failedPublishTemplateId.getId());
    failedPublishTemplateDocument.put("schema:name", "Publish compensation fixture");
    currentVersionRetryArtifact = publishTemplateDocument.deepCopy();
    currentVersionRetryArtifact.put("@id", versionRetrySourceId.getId());
    currentVersionRetryArtifact.put("schema:name", "Version retry fixture");
  }

  @BeforeEach
  public void resetArtifactServer() {
    artifactServerReturnsContent = true;
    publishingArtifact = false;
    draftingFromDraft = false;
    failingDraft = false;
    retryingDelete = false;
    refusingDelete = false;
    retryingVersionCommands = false;
    failedDraftArtifactPresent = false;
    failingPublish = false;
    publishRollbackUsedReplacementEtag = false;
    currentFailedPublishArtifact = failedPublishTemplateDocument.deepCopy();
    terminologyRequests = 0;
    lastPublishedTemplate = null;
    currentUpdateArtifact = storedTemplate.deepCopy();
    updatingArtifact = false;
    rollbackUsedReplacementEtag = false;
    creatingArtifact = false;
    createdArtifactPresent = false;
    COMPENSATING_RESTORES.set(0);
    COMPENSATING_PUBLISH_RESTORES.set(0);
    COMPENSATING_DRAFT_DELETES.set(0);
    DELETE_RETRY_ARTIFACT_DELETES.clear();
    VERSION_RETRY_PUBLISH_WRITES.set(0);
    VERSION_RETRY_DRAFT_WRITES.set(0);
    DRAFT_STATUS_GUARD_POSTS.set(0);
    COMPENSATING_DELETES.set(0);
    scriptedDocument = null;
    SCRIPTED_PUT_CONDITIONS.clear();
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
    if (artifactServer != null) {
      artifactServer.stop(0);
    }
    if (terminologyServer != null) {
      terminologyServer.stop(0);
    }
  }

  @Test
  public void malformedSubmittedTemplateIsABadRequestNotNotFound() throws Exception {
    HttpResponse<String> response = checkUpdateTemplate("[]");

    Assertions.assertEquals(400, response.statusCode(), response.body());
  }

  @Test
  public void validSubmittedTemplateCanBeChecked() throws Exception {
    HttpResponse<String> response = checkUpdateTemplate(storedTemplate.toString());

    Assertions.assertEquals(200, response.statusCode(), response.body());
    Assertions.assertTrue(JsonMapper.STRICT_MAPPER.readTree(response.body()).get("canBeUpdated").asBoolean());
  }

  /**
   * A definition that differs from the stored one cannot replace a template that has instances. The check
   * counts the change and answers canBeUpdated false, which is what makes the Designer publish and draft
   * rather than save in place. The versions it reports are the stored template's and the one after it,
   * whatever version the submitted body carries.
   */
  @Test
  public void aChangedDefinitionCannotReplaceATemplateThatHasInstances() throws Exception {
    URI diagnosisUri = URI.create("https://schema.metadatacenter.org/properties/diagnosis");
    URI notesUri = URI.create("https://schema.metadatacenter.org/properties/notes");
    scriptedDocument = new JsonArtifactRenderer().renderTemplateSchemaArtifact(TemplateSchemaArtifact.builder()
        .withJsonLdId(URI.create(templateId.getId()))
        .withName("Version check fixture")
        .withVersion(Version.fromString("1.2.3"))
        .withFieldSchema(TextField.builder().withName("Diagnosis").withPropertyUri(diagnosisUri).build())
        .withFieldSchema(TextField.builder().withName("Notes").withPropertyUri(notesUri).build())
        .build());
    ObjectNode withoutNotes = new JsonArtifactRenderer().renderTemplateSchemaArtifact(TemplateSchemaArtifact.builder()
        .withJsonLdId(URI.create(templateId.getId()))
        .withName("Version check fixture")
        .withVersion(Version.fromString("9.9.9"))
        .withFieldSchema(TextField.builder().withName("Diagnosis").withPropertyUri(diagnosisUri).build())
        .build());
    int sent = SENT_REQUESTS.size();

    HttpResponse<String> response = checkUpdateTemplate(withoutNotes.toString());

    Assertions.assertEquals(200, response.statusCode(), response.body());
    JsonNode check = JsonMapper.STRICT_MAPPER.readTree(response.body());
    Assertions.assertFalse(check.path("canBeUpdated").asBoolean(true), response.body());
    Assertions.assertEquals(1, check.path("numberOfInstances").asLong(), response.body());
    Assertions.assertEquals(1, check.path("destructiveChanges").asInt(), response.body());
    Assertions.assertEquals(0, check.path("nonDestructiveChanges").asInt(), response.body());
    Assertions.assertEquals("1.2.3", check.path("oldVersion").asText(), response.body());
    Assertions.assertEquals("1.2.4", check.path("pav:version").asText(), response.body());
    Assertions.assertEquals(0, artifactWritesSince(sent), "checking a template wrote to the artifact server");
  }

  @Test
  public void emptyArtifactServerResponseIsNotFound() throws Exception {
    artifactServerReturnsContent = false;

    HttpResponse<String> response = checkUpdateTemplate(storedTemplate.toString());

    Assertions.assertEquals(404, response.statusCode(), response.body());
  }

  private void assertFailedFreezeLeavesDraftUntouched() throws Exception {
    publishingArtifact = true;
    ObjectNode source = (ObjectNode)publishTemplateDocument.at("/_valueConstraints/ontologies/1");
    String original = source.path("acronym").asText();
    try {
      source.put("acronym", UNRESOLVED_ONTOLOGY);
      int sent = SENT_REQUESTS.size();
      var response = patchPublication(new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
          .put("@id", publishTemplateId.getId()).put("newVersion", "1.0.1").toString());
      Assertions.assertEquals(503, response.statusCode(), response.body());
      Assertions.assertEquals(0, artifactWritesSince(sent));
    } finally {
      source.put("acronym", original);
    }
  }

  @Test
  public void publishPinsResolvableTerminologyAndPreservesConfirmedUnversionedSources() throws Exception {
    assertFailedFreezeLeavesDraftUntouched();
    terminologyRequests = 0;
    publishingArtifact = true;
    ((ObjectNode) publishTemplateDocument.path("_valueConstraints")).putArray("classes").addObject()
        .put("source", "https://data.bioontology.org/ontologies/CCONT").put("uri", EFO_TERM);
    String body = "{\"@id\":\"" + publishTemplateId.getId() + "\",\"newVersion\":\"1.0.1\"}";
    int sent = SENT_REQUESTS.size();

    HttpResponse<String> response = patchPublication( body);

    Assertions.assertEquals(200, response.statusCode(), response.body());
    // The refusal tests expect no traced writes. This shows that the count sees the write a command makes
    Assertions.assertTrue(artifactWritesSince(sent) > 0, "the publication's write did not carry its request id");
    Assertions.assertEquals(3, terminologyRequests);
    Assertions.assertNotNull(lastPublishedTemplate);
    Assertions.assertEquals(CCONT_VERSION_ID,
        lastPublishedTemplate.at("/_valueConstraints/classes/0/version/id").asText(),
        "an imported class takes the release of its selected source");
    Assertions.assertEquals(TERMINOLOGY_VERSION_ID,
        lastPublishedTemplate.path("_valueConstraints").path("ontologies").path(0)
            .path("version").path("id").asText());
    Assertions.assertFalse(
        lastPublishedTemplate.path("_valueConstraints").path("ontologies").path(1).has("version"),
        "an unversioned ontology was stamped with a version");
    Assertions.assertEquals("bioportal-current",
        lastPublishedTemplate.at("/_valueConstraints/ontologies/1/sourceSystem").asText());
    Assertions.assertEquals("bibo:published", lastPublishedTemplate.path("bibo:status").asText());
  }

  /**
   * A class is published only with a release of the source it selects. When that source is unavailable,
   * lacks the class or is not stated, nothing is written, even though the class's own ontology resolves.
   */
  @Test
  public void aClassWithoutAReleaseOfItsSelectedSourceStopsPublication() throws Exception {
    CedarTemplateId draft = ownedTemplate("Class without a release of its source", "1.0.0", "bibo:draft");
    for (String entry : List.of(
        "{\"source\":\"NDDO\",\"uri\":\"" + EFO_TERM + "\"}",
        "{\"source\":\"CCONT\",\"uri\":\"http://purl.obolibrary.org/obo/OGMS_0000024\"}",
        "{\"source\":\"CCONT\",\"sourceSystem\":\"agroportal\",\"uri\":\"" + EFO_TERM + "\"}",
        "{\"uri\":\"" + EFO_TERM + "\"}",
        "{\"source\":\"CCONT\"}",
        "{\"source\":\"CCONT\",\"uri\":\"not an IRI\"}")) {
      scriptedDocument = documentOf(draft, "1.0.0", "bibo:draft");
      scriptedDocument.putObject("_valueConstraints").putArray("classes")
          .add(JsonMapper.STRICT_MAPPER.readTree(entry));
      ObjectNode before = scriptedDocument.deepCopy();

      HttpResponse<String> response = patchPublication(
          "{\"@id\":\"" + draft.getId() + "\",\"newVersion\":\"1.0.1\"}");

      Assertions.assertEquals(503, response.statusCode(), entry + ": " + response.body());
      Assertions.assertTrue(SCRIPTED_PUT_CONDITIONS.isEmpty(), entry);
      Assertions.assertEquals(before, scriptedDocument);
    }
    Assertions.assertEquals("bibo:draft", folderSession.findSchemaArtifactById(draft).getPublicationStatus().getValue());
  }

  @Test
  public void draftCreationChecksTheArtifactContentIsPublished() throws Exception {
    draftingFromDraft = true;
    String body = "{\"@id\":\"" + draftStatusMismatchTemplateId.getId()
        + "\",\"newVersion\":\"1.0.1\",\"folderId\":\"" + homeFolderId.getId()
        + "\",\"propagateSharing\":false,\"newFolderName\":\"\"}";

    HttpResponse<String> response = postVersionCommand("create-draft-artifact", body);

    Assertions.assertEquals(400, response.statusCode(), response.body());
    Assertions.assertTrue(response.body().contains("createDraftOnlyFromPublished"), response.body());
    Assertions.assertEquals(0, DRAFT_STATUS_GUARD_POSTS.get(),
        "the rejected draft source reached the artifact create endpoint");
  }

  /**
   * The identity a caller chooses for a draft is judged before anything else is: one outside the
   * templates collection is refused with 400, and one the graph already holds with 409, and neither
   * reaches the artifact server.
   */
  @Test
  public void aSuppliedDraftIdentityThatIsMalformedOrTakenIsRefusedBeforeAnyWrite() throws Exception {
    int sent = SENT_REQUESTS.size();
    Map<String, Integer> answers = Map.of(
        "https://repo.metadatacenter.orgx/template-fields/" + UUID.randomUUID(), 400,
        "draft-of-the-fixture", 400,
        templateId.getId(), 409);
    for (Map.Entry<String, Integer> answer : answers.entrySet()) {
      String body = "{\"@id\":\"" + draftStatusMismatchTemplateId.getId()
          + "\",\"newVersion\":\"1.0.1\",\"folderId\":\"" + homeFolderId.getId()
          + "\",\"propagateSharing\":false,\"newFolderName\":\"\",\"draftId\":\"" + answer.getKey() + "\"}";

      HttpResponse<String> response = postVersionCommand("create-draft-artifact", body);

      Assertions.assertEquals(answer.getValue(), response.statusCode(), answer.getKey() + ": " + response.body());
    }
    Assertions.assertEquals(0, artifactWritesSince(sent), "a refused draft identity reached the artifact server");
    Assertions.assertEquals(1, folderSession.getVersionHistory(draftStatusMismatchTemplateId).size());
  }

  /**
   * Only an artifact's owner may publish it. A Manager who is not the owner is forbidden, with the rule's
   * own key, and nothing reaches the artifact server. The owner, asking to publish what is already
   * published, is refused with a bad request. That reason concerns the artifact, not the caller.
   */
  @Test
  public void aManagerWhoIsNotTheOwnerIsForbiddenToPublish() throws Exception {
    CedarTemplateId draft = sharedWithAManager("Draft a Manager may not publish", "bibo:draft");
    CedarTemplateId published = sharedWithAManager("Published template its owner may not publish again",
        "bibo:published");
    int sent = SENT_REQUESTS.size();

    HttpResponse<String> manager = patchPublication(
        "{\"@id\":\"" + draft.getId() + "\",\"newVersion\":\"1.0.0\"}",
        TestAuthUtil.getTestUser2AuthHeader(cedarConfig));
    HttpResponse<String> owner = patchPublication(
        "{\"@id\":\"" + published.getId() + "\",\"newVersion\":\"1.0.1\"}");

    assertRefusal(manager, 403, "versioningOnlyByOwner");
    assertRefusal(owner, 400, "publishOnlyDraft");
    Assertions.assertEquals(0, artifactWritesSince(sent), "a refused publication reached the artifact server");
    Assertions.assertEquals("bibo:draft", folderSession.findSchemaArtifactById(draft).getPublicationStatus().getValue());
  }

  /**
   * Only an artifact's owner may create a draft from it. A Manager who is not the owner is forbidden,
   * with the rule's own key, and nothing reaches the artifact server. The owner, asking to draft a draft,
   * is refused with a bad request. That reason concerns the artifact, not the caller.
   */
  @Test
  public void aManagerWhoIsNotTheOwnerIsForbiddenToCreateADraft() throws Exception {
    CedarTemplateId published = sharedWithAManager("Published template a Manager may not draft", "bibo:published");
    CedarTemplateId draft = sharedWithAManager("Draft its owner may not draft", "bibo:draft");
    int sent = SENT_REQUESTS.size();

    HttpResponse<String> manager = postVersionCommand("create-draft-artifact", draftRequest(published),
        TestAuthUtil.getTestUser2AuthHeader(cedarConfig));
    HttpResponse<String> owner = postVersionCommand("create-draft-artifact", draftRequest(draft));

    assertRefusal(manager, 403, "versioningOnlyByOwner");
    assertRefusal(owner, 400, "createDraftOnlyFromPublished");
    Assertions.assertEquals(0, artifactWritesSince(sent), "a refused draft reached the artifact server");
    Assertions.assertEquals(1, folderSession.getVersionHistory(published).size(), "a refused draft reached the graph");
  }

  /**
   * A version that is missing, is not three numbers, or is 0.0.0 is refused, by publication and by draft
   * creation alike, before anything is written.
   */
  @Test
  public void aMissingOrMalformedVersionIsRefused() throws Exception {
    CedarTemplateId draft = ownedTemplate("Draft published only at a well-formed version", "1.0.0", "bibo:draft");
    CedarTemplateId published = ownedTemplate("Published template drafted only at a well-formed version",
        "1.0.0", "bibo:published");
    int sent = SENT_REQUESTS.size();

    assertRefusal(patchPublication( "{\"@id\":\"" + draft.getId() + "\"}"), 400, "invalidData");
    for (String version : List.of("", "1.0", "v1.0.1", "1.0.1-rc1", "0.0.0")) {
      assertRefusal(patchPublication(
          "{\"@id\":\"" + draft.getId() + "\",\"newVersion\":\"" + version + "\"}"), 400, "invalidData");
      assertRefusal(postVersionCommand("create-draft-artifact", draftRequest(published, version)), 400,
          "invalidData");
    }

    Assertions.assertEquals(0, artifactWritesSince(sent), "a malformed version reached the artifact server");
    Assertions.assertEquals("bibo:draft", folderSession.findSchemaArtifactById(draft).getPublicationStatus().getValue());
    Assertions.assertEquals(1, folderSession.getVersionHistory(published).size());
  }

  /**
   * A later write can supersede a publication between its document write and its graph update. The
   * publication then acknowledges what it wrote, as published at its new version, and leaves the graph
   * to its successor rather than overwriting it or restoring the document under it.
   */
  @Test
  public void aPublicationSupersededByALaterWriteAcknowledgesItselfAndLeavesTheSuccessor() throws Exception {
    CedarTemplateId draft = ownedTemplate("Superseded publication", "0.0.1", "bibo:draft");
    scriptedDocument = documentOf(draft, "0.0.1", "bibo:draft");
    var original = AbstractResourceServerResource.artifactRestoreCompletionService;
    var completion = org.mockito.Mockito.mock(
        org.metadatacenter.cedar.resource.restore.ArtifactRestoreCompletionService.class);
    try (var outbox = new org.metadatacenter.cedar.resource.restore.Neo4jArtifactRestoreOutbox(cedarConfig)) {
      // The publication's restore job is recorded, and a successor's job and graph write land at once.
      org.mockito.Mockito.when(completion.prepare(org.mockito.ArgumentMatchers.any(),
          org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyString(),
          org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer(call -> {
        org.metadatacenter.id.CedarArtifactId id = call.getArgument(0);
        CedarResourceType type = call.getArgument(1);
        // The scripted stub's tags are not revisions, and the outbox records only revisions.
        var first = outbox.prepare(id.getId(), type, call.getArgument(2), "\"2\"", false);
        var second = outbox.prepare(id.getId(), type, scriptedDocument.toString(), "\"3\"", false);
        folderSession.updateArtifactById(id, type, Map.of(
            org.metadatacenter.server.neo4j.cypher.NodeProperty.NAME, "Successor"), second.jobId());
        return first;
      });
      AbstractResourceServerResource.injectArtifactRestoreCompletionService(completion);

      HttpResponse<String> response = patchPublication(
          "{\"@id\":\"" + draft.getId() + "\",\"newVersion\":\"1.0.0\"}");

      Assertions.assertEquals(200, response.statusCode(), response.body());
      JsonNode acknowledged = JsonMapper.STRICT_MAPPER.readTree(response.body());
      Assertions.assertEquals("1.0.0", acknowledged.path("pav:version").asText(), response.body());
      Assertions.assertEquals("bibo:published", acknowledged.path("bibo:status").asText(), response.body());
      Assertions.assertEquals(1, SCRIPTED_PUT_CONDITIONS.size(), "the publication should write its document once");
      FolderServerSchemaArtifact stored = folderSession.findSchemaArtifactById(draft);
      Assertions.assertEquals("Successor", stored.getName(), "the publication overwrote its successor's graph write");
      Assertions.assertEquals("bibo:draft", stored.getPublicationStatus().getValue(),
          "the superseded publication still published the graph node");
      org.mockito.Mockito.verify(completion, org.mockito.Mockito.never()).restoreNow(
          org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    } finally {
      AbstractResourceServerResource.injectArtifactRestoreCompletionService(original);
    }
  }

  /**
   * A publication may keep the version the stored document carries but not lower it. A lower one is
   * refused before the artifact server is written, and the template stays the draft it was.
   */
  @Test
  public void aPublicationBelowTheStoredVersionIsRefusedBeforeAnyWrite() throws Exception {
    CedarTemplateId draft = ownedTemplate("Draft at 2.0.0", "2.0.0", "bibo:draft");
    scriptedDocument = documentOf(draft, "2.0.0", "bibo:draft");
    ObjectNode before = scriptedDocument.deepCopy();

    HttpResponse<String> response = patchPublication(
        "{\"@id\":\"" + draft.getId() + "\",\"newVersion\":\"1.9.9\"}");

    assertRefusal(response, 400, "invalidData");
    JsonNode parameters = JsonMapper.STRICT_MAPPER.readTree(response.body()).path("parameters");
    Assertions.assertEquals("2.0.0", parameters.path("oldVersion").asText(), response.body());
    Assertions.assertEquals("1.9.9", parameters.path("newVersion").asText(), response.body());
    Assertions.assertTrue(SCRIPTED_PUT_CONDITIONS.isEmpty(), "a lowering publication reached the artifact server");
    Assertions.assertEquals(before, scriptedDocument);
    FolderServerSchemaArtifact stored = folderSession.findSchemaArtifactById(draft);
    Assertions.assertEquals("bibo:draft", stored.getPublicationStatus().getValue());
    Assertions.assertEquals("2.0.0", stored.getVersion().getValue());
  }

  /**
   * Both stores must hold an artifact as a draft before it is published. A document the artifact server
   * already holds as published is refused, with the same key the graph would use, even though the graph
   * still calls it a draft.
   */
  @Test
  public void aDocumentAlreadyPublishedIsRefusedWhenTheGraphStillHoldsADraft() throws Exception {
    CedarTemplateId draft = ownedTemplate("Draft whose document is published", "1.0.0", "bibo:draft");
    scriptedDocument = documentOf(draft, "1.0.0", "bibo:published");

    HttpResponse<String> response = patchPublication(
        "{\"@id\":\"" + draft.getId() + "\",\"newVersion\":\"1.0.1\"}");

    assertRefusal(response, 400, "publishOnlyDraft");
    Assertions.assertTrue(SCRIPTED_PUT_CONDITIONS.isEmpty(), "the published document was written again");
    FolderServerSchemaArtifact stored = folderSession.findSchemaArtifactById(draft);
    Assertions.assertEquals("bibo:draft", stored.getPublicationStatus().getValue());
    Assertions.assertEquals("1.0.0", stored.getVersion().getValue());
  }

  /**
   * The graph judges a publication again in the transaction that records it. When it refuses one the
   * document allowed, here because the graph holds a later version than the document does, the
   * publication is answered with 409 and the draft document is put back. The putting back is conditional
   * on the ETag the publication wrote, so a write made since then would stand.
   */
  @Test
  public void aPublicationTheGraphRefusesIsAConflictAndTheDraftDocumentIsPutBack() throws Exception {
    CedarTemplateId draft = ownedTemplate("Draft the graph holds at 3.0.0", "3.0.0", "bibo:draft");
    ObjectNode draftDocument = documentOf(draft, "1.0.0", "bibo:draft");
    scriptedDocument = draftDocument.deepCopy();

    HttpResponse<String> response = patchPublication(
        "{\"@id\":\"" + draft.getId() + "\",\"newVersion\":\"2.0.0\"}");

    assertRefusal(response, 409, "versioningOnlyOnLatest");
    Assertions.assertEquals(List.of("\"scripted-0\"", "\"scripted-1\""), SCRIPTED_PUT_CONDITIONS,
        "expected the publication, conditional on the document read, then its undoing, conditional on the "
            + "publication's own ETag");
    Assertions.assertEquals(draftDocument, scriptedDocument, "the draft document was not put back");
    FolderServerSchemaArtifact stored = folderSession.findSchemaArtifactById(draft);
    Assertions.assertEquals("bibo:draft", stored.getPublicationStatus().getValue());
    Assertions.assertEquals("3.0.0", stored.getVersion().getValue());
  }

  /**
   * A draft must come after the version it is drafted from. The published version itself, or one before
   * it, is refused before anything is created, and the published template keeps its place as the latest.
   */
  @Test
  public void aDraftVersionThatDoesNotFollowThePublishedOneIsRefusedBeforeAnyWrite() throws Exception {
    CedarTemplateId published = ownedTemplate("Published at 2.0.0", "2.0.0", "bibo:published");
    scriptedDocument = documentOf(published, "2.0.0", "bibo:published");
    int sent = SENT_REQUESTS.size();

    for (String version : List.of("2.0.0", "1.9.9")) {
      HttpResponse<String> response = postVersionCommand("create-draft-artifact", draftRequest(published, version));

      assertRefusal(response, 400, "invalidData");
      JsonNode parameters = JsonMapper.STRICT_MAPPER.readTree(response.body()).path("parameters");
      Assertions.assertEquals("2.0.0", parameters.path("oldVersion").asText(), response.body());
      Assertions.assertEquals(version, parameters.path("newVersion").asText(), response.body());
    }

    Assertions.assertEquals(0, artifactWritesSince(sent), "a refused draft reached the artifact server");
    Assertions.assertEquals(1, folderSession.getVersionHistory(published).size(), "a refused draft reached the graph");
    Assertions.assertTrue(folderSession.findSchemaArtifactById(published).isLatestVersion());
  }

  /** A template in the test user's home folder at the given version and status, shared with nobody. */
  private static CedarTemplateId ownedTemplate(String name, String version, String status) {
    boolean draft = status.equals("bibo:draft");
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName(name);
    template.setVersion(version);
    template.setPublicationStatus(status);
    template.setLatestVersion(true);
    template.setLatestDraftVersion(draft);
    template.setLatestPublishedVersion(!draft);
    FolderServerArtifact created = folderSession.createResourceAsChildOfId(template, homeFolderId);
    Assertions.assertNotNull(created);
    return CedarTemplateId.build(created.getId());
  }

  /** The artifact server's document for a template, at the given version and status. */
  private static ObjectNode documentOf(CedarTemplateId id, String version, String status) {
    ObjectNode document = storedTemplate.deepCopy();
    document.put("@id", id.getId());
    document.put("pav:version", version);
    document.put("bibo:status", status);
    return document;
  }

  /** A template in the test user's home folder at the given status, on which user 2 is a Manager. */
  private static CedarTemplateId sharedWithAManager(String name, String status) throws Exception {
    boolean draft = status.equals("bibo:draft");
    FolderServerTemplate template = new FolderServerTemplate();
    template.setId(cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE));
    template.setName(name);
    template.setVersion("1.0.0");
    template.setPublicationStatus(status);
    template.setLatestVersion(true);
    template.setLatestDraftVersion(draft);
    template.setLatestPublishedVersion(!draft);
    FolderServerArtifact created = folderSession.createResourceAsChildOfId(template, homeFolderId);
    Assertions.assertNotNull(created);
    CedarTemplateId id = CedarTemplateId.build(created.getId());
    var owner = TestAuthUtil.getTestUser1(cedarConfig);
    var grant = new ResourcePermissionsRequest();
    grant.setOwner(new ResourcePermissionUser(owner.getId()));
    grant.getUserPermissions().add(new ResourcePermissionUserPermissionPair(
        new ResourcePermissionUser(TestAuthUtil.getTestUser2(cedarConfig).getId()), ResourceRole.MANAGER));
    Assertions.assertFalse(CedarDataServices.getInstance().getResourcePermissionServiceSession(
        CedarRequestContextFactory.fromUser(owner)).updateResourcePermissions(id, grant).isError());
    return id;
  }

  private static String draftRequest(CedarTemplateId source) {
    return draftRequest(source, "1.0.1");
  }

  private static String draftRequest(CedarTemplateId source, String newVersion) {
    return "{\"@id\":\"" + source.getId() + "\",\"newVersion\":\"" + newVersion + "\",\"folderId\":\""
        + homeFolderId.getId() + "\",\"propagateSharing\":false,\"newFolderName\":\"\"}";
  }

  private static void assertRefusal(HttpResponse<String> response, int status, String errorKey) throws IOException {
    Assertions.assertEquals(status, response.statusCode(), response.body());
    Assertions.assertEquals(errorKey, JsonMapper.STRICT_MAPPER.readTree(response.body()).path("errorKey").asText(),
        response.body());
  }

  /** Ambiguous successful responses may be retried, but must not create another version. */
  @Test
  @Order(1)
  public void repeatedPublishAndDraftRequestsDoNotDuplicateTheVersionChain() throws Exception {
    retryingVersionCommands = true;
    String publishBody = "{\"@id\":\"" + versionRetrySourceId.getId()
        + "\",\"newVersion\":\"1.0.1\"}";

    HttpResponse<String> firstPublish = patchPublication( publishBody);
    HttpResponse<String> repeatedPublish = patchPublication( publishBody);

    Assertions.assertEquals(200, firstPublish.statusCode(), firstPublish.body());
    Assertions.assertEquals(400, repeatedPublish.statusCode(), repeatedPublish.body());
    Assertions.assertEquals(1, VERSION_RETRY_PUBLISH_WRITES.get(),
        "a publish retry wrote the artifact a second time");

    String draftBody = "{\"@id\":\"" + versionRetrySourceId.getId()
        + "\",\"newVersion\":\"1.0.2\",\"folderId\":\"" + homeFolderId.getId()
        + "\",\"propagateSharing\":false,\"newFolderName\":\"\"}";
    HttpResponse<String> firstDraft = postVersionCommand("create-draft-artifact", draftBody);
    HttpResponse<String> repeatedDraft = postVersionCommand("create-draft-artifact", draftBody);

    Assertions.assertEquals(201, firstDraft.statusCode(), firstDraft.body());
    Assertions.assertEquals(400, repeatedDraft.statusCode(), repeatedDraft.body());
    Assertions.assertEquals(1, VERSION_RETRY_DRAFT_WRITES.get(),
        "a draft retry created a second artifact");
    Assertions.assertNotNull(folderSession.findArtifactById(versionRetryDraftId));
    Assertions.assertEquals(2, folderSession.getVersionHistory(versionRetrySourceId).size(),
        "the retried lifecycle produced more than one successor");
  }

  @Test
  @Order(-1)
  public void refusedDeletionDoesNotLeaveAnAutomaticRetry() throws Exception {
    refusingDelete = true;
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/templates/"
            + URLEncoder.encode(deleteRetryTemplateId.getId(), StandardCharsets.UTF_8)))
        .header("Authorization", authHeader).header("If-Match", "\"1\"").DELETE().build();
    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    Assertions.assertEquals(400, response.statusCode(), response.body());
    Assertions.assertNotNull(folderSession.findArtifactById(deleteRetryTemplateId));
    Assertions.assertNull(deletionJobOf(deleteRetryTemplateId.getId()),
        "a refused template deletion must not run later when its instances disappear");
  }

  /**
   * A delete retry may find that its first attempt removed the artifact before losing the graph
   * response. A 404 from the artifact server must not stop the remaining Neo4j deletion.
   */
  @Test
  @Order(Integer.MAX_VALUE - 4)
  public void deleteRetryFinishesTheGraphDeleteWhenTheArtifactIsAlreadyAbsent() throws Exception {
    retryingDelete = true;
    String requestId = nextRequestId();
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/templates/"
            + URLEncoder.encode(deleteRetryTemplateId.getId(), StandardCharsets.UTF_8)))
        .header("Authorization", authHeader)
        .header(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY, requestId)
        .header("If-Match", "*")
        .DELETE()
        .build();

    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    Assertions.assertEquals(202, response.statusCode(),
        "the graph delete should finish while the unavailable search-index cleanup remains durably pending");
    Assertions.assertNull(folderSession.findArtifactById(deleteRetryTemplateId),
        "the resumed delete left the stale graph node behind");
    // This artifact's own job, not any job: every class in the JVM shares the embedded graph, and earlier
    // classes leave deletions their artifact server never confirmed.
    Map<String, Object> job = deletionJobOf(deleteRetryTemplateId.getId());
    Assertions.assertNotNull(job, "the unavailable search index should leave a durable completion job");
    Assertions.assertEquals(Boolean.TRUE, job.get("artifactDeleted"), "the job should record the document as gone");
    Assertions.assertEquals(Boolean.TRUE, job.get("graphDeleted"), "the job should record the graph node as gone");
    Assertions.assertNotEquals(Boolean.TRUE, job.get("parked"), "the job should wait for the relay, not a person");
    Assertions.assertEquals(0, DELETE_RETRY_ARTIFACT_DELETES.stream().filter(requestId::equals).count(),
        "a preflight 404 should skip the redundant artifact DELETE");
  }

  /** A draft artifact whose graph node cannot be created must be discarded without demoting its source. */
  @Test
  @Order(Integer.MAX_VALUE - 3)
  public void graphFailureAfterDraftCreateDiscardsTheArtifactAndKeepsTheSourceLatest() throws Exception {
    failingDraft = true;
    String body = "{\"@id\":\"" + failedDraftSourceId.getId()
        + "\",\"newVersion\":\"1.0.1\",\"folderId\":\"" + failedDraftFolderId.getId()
        + "\",\"propagateSharing\":false,\"newFolderName\":\"\"}";
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/command/create-draft-artifact"))
        .header("Authorization", authHeader)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();

    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    Assertions.assertEquals(500, response.statusCode(), response.body());
    Assertions.assertFalse(failedDraftArtifactPresent,
        "the graphless draft remained in the artifact store");
    Assertions.assertEquals(1, COMPENSATING_DRAFT_DELETES.get());
    Assertions.assertTrue(folderSession.findSchemaArtifactById(failedDraftSourceId).isLatestVersion(),
        "the source was demoted before its draft reached the graph");
  }

  /** A failed graph publish must put the draft document back without racing a newer edit. */
  @Test
  @Order(Integer.MAX_VALUE - 2)
  public void graphFailureAfterPublishConditionallyRestoresTheDraft() throws Exception {
    failingPublish = true;
    String body = "{\"@id\":\"" + failedPublishTemplateId.getId()
        + "\",\"newVersion\":\"1.0.1\"}";
    HttpResponse<String> response = patchPublication(body);

    Assertions.assertEquals(500, response.statusCode(), response.body());
    Assertions.assertEquals(failedPublishTemplateDocument, currentFailedPublishArtifact,
        "the draft document was not restored after the graph publish failed");
    Assertions.assertEquals(1, COMPENSATING_PUBLISH_RESTORES.get());
    Assertions.assertTrue(publishRollbackUsedReplacementEtag,
        "the publish rollback was not guarded by the published document's ETag");
  }

  /**
   * A replacement reaches the artifact store before its metadata reaches Neo4j. Simulate the graph
   * record disappearing in that interval and require the old document to be restored with the ETag
   * of the replacement, so compensation cannot overwrite a still-newer concurrent edit.
   */
  @Test
  @Order(Integer.MAX_VALUE - 1)
  public void graphFailureAfterArtifactUpdateConditionallyRestoresThePreImage() throws Exception {
    updatingArtifact = true;
    ObjectNode replacement = storedTemplate.deepCopy();
    replacement.put("schema:name", "Replacement that must be rolled back");

    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/templates/"
            + URLEncoder.encode(templateId.getId(), StandardCharsets.UTF_8)))
        .header("Authorization", authHeader)
        .header("Content-Type", "application/json")
        .header("If-Match", "\"fixture-etag\"")
        .PUT(HttpRequest.BodyPublishers.ofString(replacement.toString()))
        .build();

    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    Assertions.assertEquals(404, response.statusCode(), response.body());
    Assertions.assertEquals(storedTemplate, currentUpdateArtifact,
        "the artifact document was not restored after the graph update failed");
    Assertions.assertEquals(1, COMPENSATING_RESTORES.get());
    Assertions.assertTrue(rollbackUsedReplacementEtag,
        "the rollback was not guarded by the ETag of the document it replaced");
  }

  /**
   * The artifact server commits before the workspace graph does. If the chosen parent disappears in
   * that gap, the failed create must delete the just-created artifact instead of leaving a graphless
   * record that the caller cannot discover or clean up.
   */
  @Test
  @Order(Integer.MAX_VALUE)
  public void graphFailureAfterArtifactCreateCompensatesTheArtifactWrite() throws Exception {
    creatingArtifact = true;
    ObjectNode requestDocument = storedTemplate.deepCopy();
    requestDocument.putNull("@id");
    requestDocument.put("schema:name", "Compensated create fixture");

    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/templates?folder_id="
            + URLEncoder.encode(failedCreateFolderId.getId(), StandardCharsets.UTF_8)))
        .header("Authorization", authHeader)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(requestDocument.toString()))
        .build();

    HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

    Assertions.assertEquals(400, response.statusCode(), response.body());
    Assertions.assertFalse(createdArtifactPresent,
        "the resource server left the failed create in the artifact store");
    Assertions.assertEquals(1, COMPENSATING_DELETES.get(),
        "the resource server did not issue exactly one compensating artifact delete");
  }

  private static HttpResponse<String> checkUpdateTemplate(String body) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/template-update-checks/"
            + URLEncoder.encode(templateId.getId(), StandardCharsets.UTF_8)))
        .header("Authorization", authHeader)
        .header(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY, nextRequestId())
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> patchPublication(String body) throws Exception {
    return patchPublication(body, authHeader);
  }

  private static HttpResponse<String> patchPublication(String body, String authorization) throws Exception {
    var patch = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(body);
    String id = patch.path("@id").asText();
    patch.remove("@id");
    var request = HttpRequest.newBuilder().uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/"
        + org.metadatacenter.id.CedarResourceAddress.selector(id) + "/publication"))
        .header("Authorization", authorization).header("Content-Type", "application/json")
        .header("If-Match", "*")
        .header(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY, nextRequestId())
        .method("PATCH", HttpRequest.BodyPublishers.ofString(patch.toString())).build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> postVersionCommand(String command, String body) throws Exception {
    return postVersionCommand(command, body, authHeader);
  }

  private static HttpResponse<String> postVersionCommand(String command, String body, String authorization)
      throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/command/" + command))
        .header("Authorization", authorization)
        .header(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY, nextRequestId())
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  /** A fresh global request id for a command, recorded so a test can count the artifact writes it caused. */
  private static String nextRequestId() {
    String id = UUID.randomUUID().toString();
    SENT_REQUESTS.add(id);
    return id;
  }

  /**
   * How many writes reached the artifact server while it served the commands this class sent after its first
   * {@code sentBefore} commands. A background relay's writes are not counted.
   */
  private static long artifactWritesSince(int sentBefore) {
    Set<String> requests = Set.copyOf(SENT_REQUESTS.subList(sentBefore, SENT_REQUESTS.size()));
    return ARTIFACT_WRITE_REQUESTS.stream().filter(requests::contains).count();
  }

  private static void handleArtifactRequest(HttpExchange exchange) throws IOException {
    if (!"GET".equals(exchange.getRequestMethod())) {
      String requestId = exchange.getRequestHeaders().getFirst(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY);
      ARTIFACT_WRITE_REQUESTS.add(requestId == null ? "" : requestId);
    }
    if (refusingDelete) {
      if (exchange.getRequestMethod().equals("GET")) {
        sendArtifactResponse(exchange, JsonMapper.STRICT_MAPPER.createObjectNode(), "\"1\"");
      } else {
        byte[] body = "{\"message\":\"The template has instances\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(400, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
      }
      return;
    }
    byte[] requestBody = exchange.getRequestBody().readAllBytes();
    if (scriptedDocument != null) {
      String etag = "\"scripted-" + SCRIPTED_PUT_CONDITIONS.size() + "\"";
      if ("GET".equals(exchange.getRequestMethod())) {
        sendArtifactResponse(exchange, scriptedDocument, etag);
      } else if ("PUT".equals(exchange.getRequestMethod())) {
        SCRIPTED_PUT_CONDITIONS.add(exchange.getRequestHeaders().getFirst("If-Match"));
        scriptedDocument = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
        sendArtifactResponse(exchange, scriptedDocument, "\"scripted-" + SCRIPTED_PUT_CONDITIONS.size() + "\"");
      } else {
        exchange.sendResponseHeaders(500, -1);
        exchange.close();
      }
      return;
    }
    if (draftingFromDraft && "GET".equals(exchange.getRequestMethod())) {
      sendArtifactResponse(exchange, draftStatusMismatchDocument, "\"draft-status-etag\"");
      return;
    }
    if (draftingFromDraft && "POST".equals(exchange.getRequestMethod())) {
      DRAFT_STATUS_GUARD_POSTS.incrementAndGet();
      exchange.sendResponseHeaders(500, -1);
      exchange.close();
      return;
    }
    if (retryingVersionCommands && "GET".equals(exchange.getRequestMethod())) {
      sendArtifactResponse(exchange, currentVersionRetryArtifact, "\"version-retry-etag\"");
      return;
    }
    if (retryingVersionCommands && "PUT".equals(exchange.getRequestMethod())) {
      currentVersionRetryArtifact = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      VERSION_RETRY_PUBLISH_WRITES.incrementAndGet();
      sendArtifactResponse(exchange, currentVersionRetryArtifact, "\"version-retry-published-etag\"");
      return;
    }
    if (retryingVersionCommands && "POST".equals(exchange.getRequestMethod())) {
      ObjectNode draft = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      draft.put("@id", versionRetryDraftId.getId());
      VERSION_RETRY_DRAFT_WRITES.incrementAndGet();
      byte[] response = draft.toString().getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.getResponseHeaders().set("Location", versionRetryDraftId.getId());
      exchange.sendResponseHeaders(201, response.length);
      exchange.getResponseBody().write(response);
      exchange.close();
      return;
    }
    if (retryingDelete) {
      if ("DELETE".equals(exchange.getRequestMethod())) {
        String requestId = exchange.getRequestHeaders().getFirst(CedarHeaderParameters.GLOBAL_REQUEST_ID_KEY);
        DELETE_RETRY_ARTIFACT_DELETES.add(requestId == null ? "" : requestId);
      }
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
      return;
    }
    if (failingDraft && "GET".equals(exchange.getRequestMethod())) {
      ObjectNode publishedSource = failedPublishTemplateDocument.deepCopy();
      publishedSource.put("bibo:status", "bibo:published");
      publishedSource.put("@id", failedDraftSourceId.getId());
      sendArtifactResponse(exchange, publishedSource, "\"fixture-etag\"");
      return;
    }
    if (failingDraft && "POST".equals(exchange.getRequestMethod())) {
      failedDraftArtifactPresent = true;
      folderSession.deleteFolderById(failedDraftFolderId);
      ObjectNode draft = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      draft.put("@id", failedDraftTemplateId.getId());
      byte[] response = draft.toString().getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.getResponseHeaders().set("Location", failedDraftTemplateId.getId());
      exchange.getResponseHeaders().set("ETag", "\"7\"");
      exchange.sendResponseHeaders(201, response.length);
      exchange.getResponseBody().write(response);
      exchange.close();
      return;
    }
    if (failingDraft && "DELETE".equals(exchange.getRequestMethod())) {
      if (!"\"7\"".equals(exchange.getRequestHeaders().getFirst("If-Match"))) {
        exchange.sendResponseHeaders(412, -1);
        exchange.close();
        return;
      }
      failedDraftArtifactPresent = false;
      COMPENSATING_DRAFT_DELETES.incrementAndGet();
      exchange.sendResponseHeaders(204, -1);
      exchange.close();
      return;
    }
    if (failingPublish && "GET".equals(exchange.getRequestMethod())) {
      sendArtifactResponse(exchange, currentFailedPublishArtifact, "\"fixture-etag\"");
      return;
    }
    if (failingPublish && "PUT".equals(exchange.getRequestMethod())) {
      String ifMatch = exchange.getRequestHeaders().getFirst("If-Match");
      ObjectNode submitted = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      if ("\"fixture-etag\"".equals(ifMatch)) {
        currentFailedPublishArtifact = submitted;
        folderSession.deleteResourceById(failedPublishTemplateId);
        sendArtifactResponse(exchange, currentFailedPublishArtifact, "\"published-etag\"");
      } else {
        publishRollbackUsedReplacementEtag = "\"published-etag\"".equals(ifMatch);
        currentFailedPublishArtifact = submitted;
        COMPENSATING_PUBLISH_RESTORES.incrementAndGet();
        sendArtifactResponse(exchange, currentFailedPublishArtifact, "\"restored-draft-etag\"");
      }
      return;
    }
    if (updatingArtifact && "GET".equals(exchange.getRequestMethod())) {
      sendArtifactResponse(exchange, currentUpdateArtifact, "\"fixture-etag\"");
      return;
    }
    if (updatingArtifact && "PUT".equals(exchange.getRequestMethod())) {
      String ifMatch = exchange.getRequestHeaders().getFirst("If-Match");
      ObjectNode submitted = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      if ("\"fixture-etag\"".equals(ifMatch)) {
        currentUpdateArtifact = submitted;
        folderSession.deleteResourceById(templateId);
        sendArtifactResponse(exchange, currentUpdateArtifact, "\"replacement-etag\"");
      } else {
        rollbackUsedReplacementEtag = "\"replacement-etag\"".equals(ifMatch);
        currentUpdateArtifact = submitted;
        COMPENSATING_RESTORES.incrementAndGet();
        sendArtifactResponse(exchange, currentUpdateArtifact, "\"restored-etag\"");
      }
      return;
    }
    if (creatingArtifact && "POST".equals(exchange.getRequestMethod())) {
      createdArtifactPresent = true;
      folderSession.deleteFolderById(failedCreateFolderId);
      ObjectNode created = storedTemplate.deepCopy();
      created.put("@id", failedCreateTemplateId.getId());
      created.put("schema:name", "Compensated create fixture");
      byte[] response = created.toString().getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.getResponseHeaders().set("Location", failedCreateTemplateId.getId());
      exchange.getResponseHeaders().set("ETag", "\"7\"");
      exchange.sendResponseHeaders(201, response.length);
      exchange.getResponseBody().write(response);
      exchange.close();
      return;
    }
    if (creatingArtifact && "DELETE".equals(exchange.getRequestMethod())) {
      if (!"\"7\"".equals(exchange.getRequestHeaders().getFirst("If-Match"))) {
        exchange.sendResponseHeaders(412, -1);
        exchange.close();
        return;
      }
      createdArtifactPresent = false;
      COMPENSATING_DELETES.incrementAndGet();
      exchange.sendResponseHeaders(204, -1);
      exchange.close();
      return;
    }
    if (!artifactServerReturnsContent) {
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
      return;
    }

    // The one document this branch holds, answered only at its own identifier, and replaced only under
    // the validator it was read with. A read or write of any other artifact finds nothing.
    ObjectNode held = publishingArtifact ? publishTemplateDocument : storedTemplate;
    if (!held.path("@id").asText().equals(artifactIdIn(exchange))) {
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
      return;
    }
    ObjectNode responseDocument;
    if ("PUT".equals(exchange.getRequestMethod())) {
      if (!"\"fixture-etag\"".equals(exchange.getRequestHeaders().getFirst("If-Match"))) {
        exchange.sendResponseHeaders(412, -1);
        exchange.close();
        return;
      }
      lastPublishedTemplate = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      responseDocument = lastPublishedTemplate;
    } else {
      responseDocument = held;
      exchange.getResponseHeaders().set("ETag", "\"fixture-etag\"");
    }
    byte[] response = responseDocument.toString().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, response.length);
    exchange.getResponseBody().write(response);
    exchange.close();
  }

  /** The artifact a request to the stub names, or null when its path names none. */
  private static String artifactIdIn(HttpExchange exchange) {
    String path = exchange.getRequestURI().getPath();
    for (CedarResourceType type : List.of(CedarResourceType.TEMPLATE, CedarResourceType.ELEMENT,
        CedarResourceType.FIELD, CedarResourceType.INSTANCE)) {
      String collection = "/" + type.getPrefix() + "/";
      if (path.startsWith(collection) && path.length() > collection.length()) {
        return cedarConfig.getLinkedDataUtil().resolveResourceId(type,
            java.net.URLDecoder.decode(path.substring(collection.length()), StandardCharsets.UTF_8));
      }
    }
    return null;
  }

  private static void sendArtifactResponse(HttpExchange exchange, ObjectNode document, String etag)
      throws IOException {
    byte[] response = document.toString().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.getResponseHeaders().set("ETag", etag);
    exchange.sendResponseHeaders(200, response.length);
    exchange.getResponseBody().write(response);
    exchange.close();
  }

  private static void handleTerminologyRequest(HttpExchange exchange) throws IOException {
    exchange.getRequestBody().readAllBytes();
    terminologyRequests++;
    String query = String.valueOf(exchange.getRequestURI().getQuery());
    if (query.contains("term_iri=")) {
      // CCONT imports the EFO class. A lookup by the class alone answers with the release of EFO.
      String id = query.equals("source_acronym=CCONT&term_iri=" + EFO_TERM) ? CCONT_VERSION_ID
          : query.equals("term_iri=" + EFO_TERM) ? "efo-version-hash" : null;
      byte[] release = ("{\"id\":\"" + id + "\"}").getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(id == null ? 404 : 200, id == null ? -1 : release.length);
      if (id != null) exchange.getResponseBody().write(release);
      exchange.close();
      return;
    }
    if (!exchange.getRequestURI().getPath().equals("/versions/current")
        || ("source_acronym=" + UNRESOLVED_ONTOLOGY).equals(exchange.getRequestURI().getQuery())) {
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
      return;
    }
    byte[] response = ("source_acronym=GAZ".equals(exchange.getRequestURI().getQuery())
        ? """
          {"mode":"unversioned","sourceSystem":"bioportal-current","sourceAcronym":"GAZ"}
          """
        : "{\"id\":\"" + TERMINOLOGY_VERSION_ID + "\"}")
        .getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, response.length);
    exchange.getResponseBody().write(response);
    exchange.close();
  }

  /** The deletion job the durable outbox holds for one artifact, or null when it holds none. */
  private static Map<String, Object> deletionJobOf(String id) {
    Neo4jConfig neo4j = Neo4jConfig.fromCedarConfig(cedarConfig);
    try (Driver driver = GraphDatabase.driver(neo4j.getUri(), AuthTokens.basic(neo4j.getUserName(), neo4j.getUserPassword()));
         Session session = driver.session()) {
      var found = session.run("MATCH (e:CedarArtifactDeletionOutbox {resourceId:$id}) RETURN properties(e) AS job",
          Map.of("id", id));
      return found.hasNext() ? found.single().get("job").asMap() : null;
    }
  }
}
