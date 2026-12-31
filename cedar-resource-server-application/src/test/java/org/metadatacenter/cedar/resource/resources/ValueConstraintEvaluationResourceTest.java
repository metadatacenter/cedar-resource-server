package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.dropwizard.testing.DropwizardTestSupport;
import io.dropwizard.testing.ResourceHelpers;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.GraphDbObjectBuilder;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;
import org.metadatacenter.util.test.TestHttpClient;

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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Expansion, term validation and semantic diff of saved coded value constraints over HTTP, with the workspace graph
 * embedded and both the artifact server and the terminology server replaced by stubs.
 *
 * <p>The artifact stub keeps definitions as the artifact server does and answers an exact-version read only with the
 * published revision at exactly that version. The terminology stub records every request and answers with a fixed
 * body, so each case shows both what the resource server sent and that it relayed the answer unchanged.
 */
@Tag("integration")
public class ValueConstraintEvaluationResourceTest {

  private static final String COLLECTION = "/value-constraints/";
  private static final String EXPANSION = "{\"status\":\"complete\",\"total\":1,\"totalCapped\":false,\"offset\":0,"
      + "\"limit\":50,\"members\":[{\"iri\":\"http://purl.obolibrary.org/obo/CL_0000066\",\"inactive\":false}],"
      + "\"diagnostics\":[]}";
  private static final String DIFF = "{\"status\":\"complete\",\"beforeTotal\":1,\"afterTotal\":2,\"sharedCount\":1,"
      + "\"totalCapped\":false,\"truncated\":false,\"addedCount\":1,\"removedCount\":0,\"newlyObsoleteCount\":0,"
      + "\"labelsChangedCount\":0,\"pathsChangedCount\":0,\"metadataChangedCount\":0,\"added\":[],\"removed\":[],"
      + "\"newlyObsolete\":[],\"labelsChanged\":[],\"pathsChanged\":[],\"metadataChanged\":[],\"diagnostics\":[]}";
  private static final String VERIFICATION = "{\"status\":\"passed\",\"code\":\"controlledTermVerified\","
      + "\"message\":\"The term is admitted.\",\"iri\":\"http://purl.obolibrary.org/obo/CL_0000066\"}";

  private static final Map<String, ObjectNode> STORED = new ConcurrentHashMap<>();
  /** Every exact-version read the artifact stub answered, as "identifier@version". */
  private static final List<String> EXACT_READS = new CopyOnWriteArrayList<>();
  /** Every request the terminology stub received. */
  private static final List<Evaluation> EVALUATIONS = new CopyOnWriteArrayList<>();
  /** The status the terminology stub answers with; 0 drops the connection without an answer. */
  private static final AtomicInteger TERMINOLOGY_STATUS = new AtomicInteger(200);

  /** One request the terminology stub received. */
  private record Evaluation(String path, JsonNode body, @Nullable String authorization) {
  }

  private static final HttpServer artifactServer;
  private static final HttpServer terminologyServer;

  static {
    try {
      artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      terminologyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new ExceptionInInitializerError(e);
    }
    artifactServer.createContext("/", ValueConstraintEvaluationResourceTest::handleArtifactRequest);
    artifactServer.start();
    terminologyServer.createContext("/", ValueConstraintEvaluationResourceTest::handleTerminologyRequest);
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
  }

  private static final DropwizardTestSupport<ResourceServerConfiguration> SERVER =
      new DropwizardTestSupport<>(ResourceServerApplication.class, ResourceHelpers.resourceFilePath("test-config.yml"));

  private static CedarConfig cedarConfig;
  private static String ownerAuth;
  private static String strangerAuth;
  private static FolderServiceSession owner;
  private static FolderServiceSession stranger;
  private static CedarFolderId ownerHome;
  private static CedarFolderId strangerHome;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    ownerAuth = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    strangerAuth = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);
    owner = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig)));
    stranger = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser2(cedarConfig)));
    ownerHome = owner.findHomeFolderOf().getResourceId();
    strangerHome = stranger.findHomeFolderOf().getResourceId();
  }

  @AfterAll
  public static void oneTimeTearDown() {
    SERVER.after();
    artifactServer.stop(0);
    terminologyServer.stop(0);
  }

  @BeforeEach
  public void resetTheStubs() {
    TERMINOLOGY_STATUS.set(200);
    EVALUATIONS.clear();
    EXACT_READS.clear();
  }

  // GET /value-constraints/{id}/expand

  @Test
  public void aFlatDefinitionIsExpandedAndTheAnswerRelayedUnchanged() throws Exception {
    String id = owned("0.0.1", BiboStatus.DRAFT, coded(classes("0000066", "0000236")));

    HttpResponse<String> answer = get(path(id) + "/expand", ownerAuth);

    assertEquals(200, answer.statusCode(), answer.body());
    assertEquals(JsonMapper.STRICT_MAPPER.readTree(EXPANSION), JsonMapper.STRICT_MAPPER.readTree(answer.body()));
    assertEquals("no-store", answer.headers().firstValue("Cache-Control").orElse(""));
    Evaluation sent = onlyEvaluation("/value-constraints/expand");
    assertEquals(Set.of("valueConstraints"), fieldNames(sent.body()), "no parameter was sent, so none is forwarded");
    assertEquals(STORED.get(id).at("/_valueConstraints/values"), sent.body().at("/valueConstraints/values"));
    assertEquals(Set.of("values"), fieldNames(sent.body().path("valueConstraints")));
    assertNull(sent.authorization(), "the terminology routes are anonymous, so no credential is sent");
    assertEquals(List.of(), EXACT_READS);
  }

  @Test
  public void aComposedDefinitionIsExpandedWithEveryReferenceResolvedIncludingAPrivateOne() throws Exception {
    String hidden = strangers("Stranger's private leaf", classes("9000001"));
    String parent = owned("1.0.0", BiboStatus.PUBLISHED, coded(list(reference(hidden, "1.0.0"))));
    String excluded = owned("1.0.0", BiboStatus.PUBLISHED, coded(classes("9000002")));
    ObjectNode rules = coded(list(intersection(classOperand("0000066"), reference(parent, "1.0.0"))));
    rules.set("exclude", list(reference(excluded, "1.0.0")));
    String id = owned("0.0.1", BiboStatus.DRAFT, rules);
    assertEquals(403, get(path(hidden), ownerAuth).statusCode(), "the owner can not read the leaf itself");

    HttpResponse<String> answer = get(path(id) + "/expand", ownerAuth);

    assertEquals(200, answer.statusCode(), answer.body());
    JsonNode sent = onlyEvaluation("/value-constraints/expand").body().path("valueConstraints");
    JsonNode resolvedParent = sent.at("/values/0/of/1");
    assertEquals(parent, resolvedParent.path("id").asText(), sent.toString());
    assertEquals(hidden, resolvedParent.at("/resolved/values/0/id").asText());
    assertEquals("http://purl.obolibrary.org/obo/CL_9000001",
        resolvedParent.at("/resolved/values/0/resolved/values/0/termIri").asText(),
        "the private leaf's rules are evaluated");
    assertEquals("http://purl.obolibrary.org/obo/CL_9000002", sent.at("/exclude/0/resolved/values/0/termIri").asText());
    assertEquals(Set.of(parent + "@1.0.0", hidden + "@1.0.0", excluded + "@1.0.0"), Set.copyOf(EXACT_READS),
        "every dependency is read as its exact publication");
    assertFalse(sent.toString().contains("Stranger's private leaf"), "the private leaf's metadata was sent");
    assertFalse(answer.body().contains(hidden), "the private leaf's identity was returned");
  }

  @Test
  public void everyDeclaredExpansionParameterIsForwarded() throws Exception {
    String id = owned("0.0.1", BiboStatus.DRAFT, coded(classes("0000066")));

    HttpResponse<String> answer = get(path(id) + "/expand?filter=" + encode("T cell") + "&limit=20&count=20"
        + "&offset=40&activeOnly=true&lang=fr&unknown=dropped", ownerAuth);

    assertEquals(200, answer.statusCode(), answer.body());
    JsonNode sent = onlyEvaluation("/value-constraints/expand").body();
    assertEquals(Set.of("valueConstraints", "filter", "limit", "count", "offset", "activeOnly", "lang"),
        fieldNames(sent));
    assertEquals("T cell", sent.path("filter").asText());
    assertEquals(20, sent.path("limit").asInt());
    assertEquals(20, sent.path("count").asInt());
    assertEquals(40, sent.path("offset").asInt());
    assertTrue(sent.path("activeOnly").asBoolean());
    assertEquals("fr", sent.path("lang").asText());

    get(path(id) + "/expand?count=7", ownerAuth);
    assertEquals(Set.of("valueConstraints", "count"), fieldNames(EVALUATIONS.get(1).body()));
  }

  @Test
  public void anExpansionOfAnUncodedDefinitionOrOutOfBoundsPageIsRefusedWithoutAsking() throws Exception {
    String text = owned("0.0.1", BiboStatus.DRAFT, null);
    String coded = owned("0.0.1", BiboStatus.DRAFT, coded(classes("0000066")));

    HttpResponse<String> uncoded = get(path(text) + "/expand", ownerAuth);
    assertEquals(400, uncoded.statusCode(), uncoded.body());
    assertEquals("incompatible-datatype", json(uncoded).path("errorReasonKey").asText());
    for (String query : List.of("limit=0", "limit=201", "count=0", "count=201", "limit=5&count=6", "offset=-1")) {
      HttpResponse<String> refused = get(path(coded) + "/expand?" + query, ownerAuth);
      assertEquals(400, refused.statusCode(), query + ": " + refused.body());
      assertEquals("invalidInput", json(refused).path("errorKey").asText(), query);
    }
    assertEquals(400, get(path(coded) + "/expand?activeOnly=yes", ownerAuth).statusCode(),
        "a Boolean parameter accepts only true or false");
    assertEquals(List.of(), EVALUATIONS, "a refused request reached the terminology server");
  }

  @Test
  public void anExpansionRequiresTheCallersReadAccess() throws Exception {
    String id = owned("0.0.1", BiboStatus.DRAFT, coded(classes("0000066")));
    String missing = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);

    assertEquals(401, get(path(id) + "/expand", null).statusCode());
    assertEquals(403, get(path(id) + "/expand", strangerAuth).statusCode());
    assertEquals(404, get(path(missing) + "/expand", ownerAuth).statusCode());
    String field = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD);
    assertEquals(404, get(path(field) + "/expand", ownerAuth).statusCode(), "an identifier of another kind");
    assertEquals(List.of(), EVALUATIONS);
  }

  @Test
  public void aTerminologyOutageIsUnavailableAndARefusalIsRelayed() throws Exception {
    String id = owned("0.0.1", BiboStatus.DRAFT, coded(classes("0000066")));

    for (int status : List.of(500, 502, 404, 0)) {
      TERMINOLOGY_STATUS.set(status);
      HttpResponse<String> answer = get(path(id) + "/expand", ownerAuth);
      assertEquals(503, answer.statusCode(), status + ": " + answer.body());
      assertEquals("upstreamServerError", json(answer).path("errorKey").asText());
    }
    TERMINOLOGY_STATUS.set(400);
    HttpResponse<String> refused = get(path(id) + "/expand?lang=" + encode("not a tag"), ownerAuth);
    assertEquals(400, refused.statusCode(), refused.body());
    assertEquals("lang must be a BCP-47 language tag", json(refused).path("message").asText());
  }

  @Test
  public void aBrokenReferenceIsRefusedWithoutAskingTheTerminologyServer() throws Exception {
    String gone = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    String id = owned("0.0.1", BiboStatus.DRAFT, coded(list(reference(gone, "1.0.0"))));

    HttpResponse<String> answer = get(path(id) + "/expand", ownerAuth);

    assertEquals(403, answer.statusCode(), answer.body());
    assertEquals("dependency-unavailable", json(answer).path("errorReasonKey").asText());
    assertFalse(answer.body().contains(gone), "the refusal names the unavailable revision");
    assertEquals(List.of(), EVALUATIONS);
  }

  // GET /open/value-constraints/{id}/expand

  @Test
  public void anOpenDefinitionIsExpandedAnonymouslyWithItsPrivateDependencies() throws Exception {
    String hidden = strangers("Private dependency of an open definition", classes("9000003"));
    String id = owned("1.0.0", BiboStatus.PUBLISHED, coded(list(reference(hidden, "1.0.0"), classOperand("0000066"))));
    assertTrue(owner.setOpen(CedarValueConstraintId.build(id)));

    for (String auth : java.util.Arrays.asList(null, ownerAuth, "apiKey invalid")) {
      EVALUATIONS.clear();
      HttpResponse<String> answer = get("/open" + path(id) + "/expand?limit=10&lang=fr", auth);
      assertEquals(200, answer.statusCode(), answer.body());
      assertEquals("no-store", answer.headers().firstValue("Cache-Control").orElse(""));
      assertEquals(JsonMapper.STRICT_MAPPER.readTree(EXPANSION), json(answer));
      JsonNode sent = onlyEvaluation("/value-constraints/expand").body();
      assertEquals("http://purl.obolibrary.org/obo/CL_9000003",
          sent.at("/valueConstraints/values/0/resolved/values/0/termIri").asText());
      assertEquals(10, sent.path("limit").asInt());
      assertEquals("fr", sent.path("lang").asText());
      assertFalse(answer.body().contains(hidden));
    }
    String bare = id.substring(id.lastIndexOf('/') + 1);
    assertEquals(200, get("/open/value-constraints/" + bare + "/expand", null).statusCode(),
        "a bare identifier names the same definition");
  }

  @Test
  public void aPrivateOrMissingDefinitionIsNotExpandedAnonymously() throws Exception {
    String closed = owned("1.0.0", BiboStatus.PUBLISHED, coded(classes("0000066")));
    String missing = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);

    for (String auth : java.util.Arrays.asList(null, ownerAuth)) {
      HttpResponse<String> refused = get("/open" + path(closed) + "/expand", auth);
      assertEquals(401, refused.statusCode(), "a private definition stays private even for its owner");
      assertEquals("no-store", refused.headers().firstValue("Cache-Control").orElse(""));
      assertEquals(401, get("/open" + path(closed) + "/expand?limit=0", auth).statusCode(),
          "openness is decided before any parameter is read");
    }
    HttpResponse<String> absent = get("/open" + path(missing) + "/expand", null);
    assertEquals(404, absent.statusCode(), absent.body());
    assertEquals("no-store", absent.headers().firstValue("Cache-Control").orElse(""));
    assertEquals(List.of(), EVALUATIONS);

    assertTrue(owner.setOpen(CedarValueConstraintId.build(closed)));
    HttpResponse<String> badPage = get("/open" + path(closed) + "/expand?limit=201", null);
    assertEquals(400, badPage.statusCode(), badPage.body());
    assertEquals("no-store", badPage.headers().firstValue("Cache-Control").orElse(""));
    assertTrue(owner.setNotOpen(CedarValueConstraintId.build(closed)));
    assertEquals(401, get("/open" + path(closed) + "/expand", null).statusCode(), "revocation is immediate");

    String text = owned("1.0.0", BiboStatus.PUBLISHED, null);
    assertTrue(owner.setOpen(CedarValueConstraintId.build(text)));
    HttpResponse<String> uncoded = get("/open" + path(text) + "/expand", null);
    assertEquals(400, uncoded.statusCode(), uncoded.body());
    assertEquals("no-store", uncoded.headers().firstValue("Cache-Control").orElse(""));
    assertEquals(List.of(), EVALUATIONS);
  }

  // POST /value-constraints/{id}/validate-term

  @Test
  public void aTermIsVerifiedByItsIriOrBySystemAndCode() throws Exception {
    String hidden = strangers("Private dependency of a verification", classes("9000004"));
    String id = owned("0.0.1", BiboStatus.DRAFT, coded(list(reference(hidden, "1.0.0"))));

    HttpResponse<String> byIri = post(path(id) + "/validate-term",
        "{\"termIri\": \"http://purl.obolibrary.org/obo/CL_9000004\"}", ownerAuth);
    assertEquals(200, byIri.statusCode(), byIri.body());
    assertEquals(JsonMapper.STRICT_MAPPER.readTree(VERIFICATION), json(byIri));
    JsonNode sent = onlyEvaluation("/bioportal/validate-term").body();
    assertEquals(Set.of("termIri", "valueConstraints"), fieldNames(sent));
    assertEquals("http://purl.obolibrary.org/obo/CL_9000004", sent.path("termIri").asText());
    assertEquals("http://purl.obolibrary.org/obo/CL_9000004",
        sent.at("/valueConstraints/values/0/resolved/values/0/termIri").asText());

    EVALUATIONS.clear();
    HttpResponse<String> byCode = post(path(id) + "/validate-term",
        "{\"system\": \"CL\", \"code\": \"CL:9000004\", \"version\": \"2026-01-01\"}", ownerAuth);
    assertEquals(200, byCode.statusCode(), byCode.body());
    sent = onlyEvaluation("/bioportal/validate-term").body();
    assertEquals(Set.of("system", "code", "version", "valueConstraints"), fieldNames(sent));
    assertEquals("CL:9000004", sent.path("code").asText());
    assertEquals("2026-01-01", sent.path("version").asText());

    EVALUATIONS.clear();
    // Full policy returned by the terminology fixture, including its content and notation identities.
    JsonNode mapping = JsonMapper.STRICT_MAPPER.readTree("""
        {
          "format": "CEDAR-code-mapping-v1",
          "release": "01d9402fc60135a63be7b9e8f41aea92477d235db9665de02f79576d78e3297d",
          "notations": "6bd044db6ef88ee02d36426409af88bac22961149b04d264b2f81256eb170da8",
          "notationsCaptured": true,
          "caseSensitive": false,
          "policy": 1,
          "derivation": "hashFragment https://vocab.example.org/test#",
          "id": "f79ae5414f0e1ffa4ef43b471f1cf2431687c82e3c3fb76ec7e05f750cf37435"
        }
        """);
    String mappingId = mapping.path("id").asText();
    ObjectNode request = JsonMapper.STRICT_MAPPER.createObjectNode()
        .put("system", "https://vocab.example.org/test").put("code", "abc").put("codeMapping", mappingId);
    HttpResponse<String> byCodeWithMappingId = post(path(id) + "/validate-term", request.toString(), ownerAuth);
    assertEquals(200, byCodeWithMappingId.statusCode(), byCodeWithMappingId.body());
    sent = onlyEvaluation("/bioportal/validate-term").body();
    assertEquals(Set.of("system", "code", "codeMapping", "valueConstraints"), fieldNames(sent));
    assertEquals(mappingId, sent.path("codeMapping").asText());

    EVALUATIONS.clear();
    request.set("codeMapping", mapping);
    HttpResponse<String> byCodeWithFullMapping = post(path(id) + "/validate-term", request.toString(), ownerAuth);
    assertEquals(200, byCodeWithFullMapping.statusCode(), byCodeWithFullMapping.body());
    sent = onlyEvaluation("/bioportal/validate-term").body();
    assertEquals(Set.of("system", "code", "codeMapping", "valueConstraints"), fieldNames(sent));
    assertEquals(mapping, sent.path("codeMapping"));
    assertEquals(request.path("system"), sent.path("system"));
    assertEquals(request.path("code"), sent.path("code"));
  }

  @Test
  public void aMalformedSelectorAnUncodedDefinitionOrAnUnreadableOneIsRefused() throws Exception {
    String id = owned("0.0.1", BiboStatus.DRAFT, coded(classes("0000066")));
    String text = owned("0.0.1", BiboStatus.DRAFT, null);

    for (String body : List.of("{}", "{\"termIri\": \"http://x.org/1\", \"system\": \"CL\", \"code\": \"1\"}",
        "{\"termIri\": \"http://x.org/1\", \"extra\": true}", "{\"system\": \"CL\"}", "[]", "{\"termIri\":")) {
      HttpResponse<String> refused = post(path(id) + "/validate-term", body, ownerAuth);
      assertEquals(400, refused.statusCode(), body + ": " + refused.body());
    }
    HttpResponse<String> uncoded = post(path(text) + "/validate-term", "{\"termIri\": \"http://x.org/1\"}", ownerAuth);
    assertEquals(400, uncoded.statusCode(), uncoded.body());
    assertEquals("incompatible-datatype", json(uncoded).path("errorReasonKey").asText());
    assertEquals(403, post(path(id) + "/validate-term", "{\"termIri\": \"http://x.org/1\"}", strangerAuth)
        .statusCode());
    assertEquals(401, post(path(id) + "/validate-term", "{\"termIri\": \"http://x.org/1\"}", null).statusCode());
    assertEquals(List.of(), EVALUATIONS);
  }

  // GET /value-constraints/{id}/diff

  @Test
  public void aDiffComparesAgainstAsBeforeAndThePathAsAfter() throws Exception {
    String v1 = owned("1.0.0", BiboStatus.PUBLISHED, coded(classes("0000066")));
    String v2 = owned("0.0.1", BiboStatus.DRAFT, coded(classes("0000066", "0000236")));
    String bare = v1.substring(v1.lastIndexOf('/') + 1);

    HttpResponse<String> answer = get(path(v2) + "/diff?against=" + bare + "&lang=de", ownerAuth);

    assertEquals(200, answer.statusCode(), answer.body());
    assertEquals(JsonMapper.STRICT_MAPPER.readTree(DIFF), json(answer));
    assertEquals("no-store", answer.headers().firstValue("Cache-Control").orElse(""));
    JsonNode sent = onlyEvaluation("/value-constraints/diff").body();
    assertEquals(Set.of("before", "after", "lang"), fieldNames(sent));
    assertEquals(STORED.get(v1).at("/_valueConstraints/values"), sent.at("/before/values"), "before is against");
    assertEquals(STORED.get(v2).at("/_valueConstraints/values"), sent.at("/after/values"), "after is the path");
    assertEquals("de", sent.path("lang").asText());

    EVALUATIONS.clear();
    assertEquals(200, get(path(v2) + "/diff?against=" + encode(v1), ownerAuth).statusCode(),
        "against also accepts the full IRI");
    assertEquals(Set.of("before", "after"), fieldNames(onlyEvaluation("/value-constraints/diff").body()));
  }

  @Test
  public void aDiffRequiresReadAccessToBothSidesAndBothCoded() throws Exception {
    String mine = owned("0.0.1", BiboStatus.DRAFT, coded(classes("0000066")));
    String theirs = strangers("Stranger's comparison target", classes("0000236"));
    String text = owned("0.0.1", BiboStatus.DRAFT, null);
    String missing = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);

    assertEquals(403, get(path(mine) + "/diff?against=" + encode(theirs), ownerAuth).statusCode(),
        "the caller may not read against");
    assertEquals(403, get(path(theirs) + "/diff?against=" + encode(mine), ownerAuth).statusCode(),
        "the caller may not read the subject");
    assertEquals(404, get(path(mine) + "/diff?against=" + encode(missing), ownerAuth).statusCode());
    assertEquals(404, get(path(missing) + "/diff?against=" + encode(mine), ownerAuth).statusCode());
    for (String query : List.of("", "?against=", "?against=%20")) {
      HttpResponse<String> refused = get(path(mine) + "/diff" + query, ownerAuth);
      assertEquals(400, refused.statusCode(), query + ": " + refused.body());
      assertEquals("missingParameter", json(refused).path("errorKey").asText());
    }
    for (String[] sides : List.of(new String[] {mine, text}, new String[] {text, mine})) {
      HttpResponse<String> uncoded = get(path(sides[0]) + "/diff?against=" + encode(sides[1]), ownerAuth);
      assertEquals(400, uncoded.statusCode(), uncoded.body());
      assertEquals("incompatible-datatype", json(uncoded).path("errorReasonKey").asText());
    }
    assertEquals(401, get(path(mine) + "/diff?against=" + encode(mine), null).statusCode());
    assertEquals(List.of(), EVALUATIONS);
  }

  // Fixtures

  private static ObjectNode classOperand(String code) {
    var term = JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "term");
    term.putObject("vocabulary").put("acronym", "CL").put("system", "bioportal");
    return term.put("termIri", "http://purl.obolibrary.org/obo/CL_" + code)
        .put("termLabel", "cell " + code);
  }

  private static ArrayNode classes(String... codes) {
    ArrayNode values = JsonMapper.STRICT_MAPPER.createArrayNode();
    for (String code : codes) values.add(classOperand(code));
    return values;
  }

  private static ObjectNode reference(String id, String version) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "reference").put("id", id).put("version", version);
  }

  private static ObjectNode intersection(ObjectNode... operands) {
    ObjectNode intersection = JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "intersection");
    ArrayNode of = intersection.putArray("of");
    for (ObjectNode operand : operands) of.add(operand);
    return intersection;
  }

  private static ArrayNode list(ObjectNode... operands) {
    ArrayNode values = JsonMapper.STRICT_MAPPER.createArrayNode();
    for (ObjectNode operand : operands) values.add(operand);
    return values;
  }

  private static ObjectNode coded(ArrayNode values) {
    ObjectNode rules = JsonMapper.STRICT_MAPPER.createObjectNode().put("datatype", "iri");
    rules.set("values", values);
    return rules;
  }

  /** A definition the owner holds in their home folder, with the given rules, or string rules when they are null. */
  private static String owned(String version, BiboStatus status, @Nullable ObjectNode rules) {
    return registered(owner, ownerHome, "Owner's definition", version, status, rules);
  }

  /** A published coded definition only the other test user may read. */
  private static String strangers(String name, ArrayNode values) {
    return registered(stranger, strangerHome, name, "1.0.0", BiboStatus.PUBLISHED, coded(values));
  }

  private static String registered(FolderServiceSession session, CedarFolderId folder, String name, String version,
                                   BiboStatus status, @Nullable ObjectNode rules) {
    String id = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    // The artifact server stores what its reader accepts, so each fixture is written as YAML and transcoded. JSON is
    // YAML's flow style, so the rules are written as JSON.
    StringBuilder yaml = new StringBuilder("""
        type: value-constraint
        name: %s
        description: Evaluation fixture
        id: %s
        status: %s
        version: %s
        modelVersion: 1.7.0
        """.formatted(name, id, status == BiboStatus.PUBLISHED ? "published" : "draft", version));
    if (rules == null) {
      yaml.append("datatype: xsd:string\nminLength: 2\n");
    } else {
      rules.properties().forEach(rule -> yaml.append(rule.getKey()).append(": ").append(rule.getValue()).append('\n'));
    }
    ObjectNode document;
    try {
      document = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(org.metadatacenter.util.artifact.ArtifactYamlTranscoder
          .yamlToJsonString(yaml.toString(), CedarResourceType.VALUE_CONSTRAINT));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
    STORED.put(id, document);
    var node = GraphDbObjectBuilder.forResourceType(CedarResourceType.VALUE_CONSTRAINT,
        CedarValueConstraintId.build(id), name, "Evaluation fixture", null, ResourceVersion.forValue(version), status);
    if (node instanceof FolderServerSchemaArtifact schemaArtifact) {
      schemaArtifact.setLatestVersion(true);
      schemaArtifact.setLatestDraftVersion(status == BiboStatus.DRAFT);
      schemaArtifact.setLatestPublishedVersion(status == BiboStatus.PUBLISHED);
    }
    if (session.createResourceAsChildOfId(node, folder) == null) {
      throw new AssertionError("the fixture was not registered");
    }
    return id;
  }

  private static Evaluation onlyEvaluation(String path) {
    assertEquals(1, EVALUATIONS.size(), EVALUATIONS.toString());
    Evaluation evaluation = EVALUATIONS.get(0);
    assertEquals(path, evaluation.path());
    return evaluation;
  }

  private static JsonNode json(HttpResponse<String> answer) throws IOException {
    return JsonMapper.STRICT_MAPPER.readTree(answer.body());
  }

  private static Set<String> fieldNames(JsonNode node) {
    Set<String> names = new java.util.HashSet<>();
    node.fieldNames().forEachRemaining(names::add);
    return names;
  }

  private static String path(String id) {
    return COLLECTION + encode(id);
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static HttpResponse<String> get(String path, @Nullable String auth) throws Exception {
    return send("GET", path, null, auth);
  }

  private static HttpResponse<String> post(String path, String body, @Nullable String auth) throws Exception {
    return send("POST", path, body, auth);
  }

  private static HttpResponse<String> send(String method, String path, @Nullable String body, @Nullable String auth)
      throws Exception {
    HttpRequest.Builder request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + path))
        .header("Accept", "application/json");
    if (auth != null) request.header("Authorization", auth);
    if (body != null) request.header("Content-Type", "application/json");
    request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    return TestHttpClient.send(request.build());
  }

  // The stub servers

  private static void handleArtifactRequest(HttpExchange exchange) throws IOException {
    exchange.getRequestBody().readAllBytes();
    String path = exchange.getRequestURI().getPath();
    if (!"GET".equals(exchange.getRequestMethod()) || !path.startsWith(COLLECTION)) {
      // A reused fork can relay pending jobs from earlier suites; defer them.
      exchange.sendResponseHeaders(503, -1);
      exchange.close();
      return;
    }
    String id = cedarConfig.getLinkedDataUtil().resolveResourceId(CedarResourceType.VALUE_CONSTRAINT,
        URLDecoder.decode(path.substring(COLLECTION.length()), StandardCharsets.UTF_8));
    ObjectNode stored = STORED.get(id);
    String query = exchange.getRequestURI().getRawQuery();
    if (query != null && query.startsWith("exact_version=")) {
      String version = URLDecoder.decode(query.substring("exact_version=".length()), StandardCharsets.UTF_8);
      EXACT_READS.add(id + "@" + version);
      if (stored == null || !"bibo:published".equals(stored.path("bibo:status").asText())
          || !version.equals(stored.path("pav:version").asText())) {
        stored = null;
      }
    }
    if (stored == null) {
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
      return;
    }
    respond(exchange, 200, stored.toString());
  }

  private static void handleTerminologyRequest(HttpExchange exchange) throws IOException {
    byte[] body = exchange.getRequestBody().readAllBytes();
    String path = exchange.getRequestURI().getPath();
    EVALUATIONS.add(new Evaluation(path, JsonMapper.STRICT_MAPPER.readTree(body),
        exchange.getRequestHeaders().getFirst("Authorization")));
    int status = TERMINOLOGY_STATUS.get();
    if (status == 0) {
      exchange.close();
      return;
    }
    if (status == 400) {
      respond(exchange, 400, "{\"statusCode\":400,\"message\":\"lang must be a BCP-47 language tag\"}");
      return;
    }
    if (status != 200) {
      respond(exchange, status, "{\"message\":\"terminology failure\"}");
      return;
    }
    respond(exchange, 200, switch (path) {
      case "/value-constraints/expand" -> EXPANSION;
      case "/value-constraints/diff" -> DIFF;
      case "/bioportal/validate-term" -> VERIFICATION;
      default -> "{}";
    });
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] payload = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, payload.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(payload);
    }
  }
}
