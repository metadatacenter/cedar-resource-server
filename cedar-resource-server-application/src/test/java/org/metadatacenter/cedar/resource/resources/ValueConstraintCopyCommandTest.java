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
import org.junit.jupiter.api.Test;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.ClassScopedSearchPermissionServices;
import org.metadatacenter.cedar.resource.ResourceServerApplication;
import org.metadatacenter.cedar.resource.ResourceServerConfiguration;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.GraphDbObjectBuilder;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.NoOpNodeIndexingService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.EmbeddedCedarNeo4j;
import org.metadatacenter.util.test.TestAuthUtil;
import org.metadatacenter.util.test.TestHttpClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The copy command for standalone value constraints, and for fields that bind one.
 *
 * <p>A value-constraint copy starts a fresh, independent series in the target folder: a draft at 0.0.1
 * with a new identity, no predecessor and the caller's ownership, whether its source is a draft or
 * published. It is a definition write, so the deployment's switch gates it.
 *
 * <p>A value constraint that references others is copied only if the caller may read each revision it names,
 * since the copy makes a new use of each. A revision those reference in turn is read as its exact publication.
 *
 * <p>A copy of a bound field is a new use of the revision it references. It is refused unless the
 * deployment enables binding writes and the caller may newly bind that exact revision. Only an
 * authorized copy reaches the artifact server with the resource server's binding parameter.
 *
 * <p>The stub artifact server records every write it receives, so each refusal is shown to have written
 * nothing.
 */
@Tag("integration")
public class ValueConstraintCopyCommandTest {

  private static final String VALUE_CONSTRAINTS = "value-constraints";
  private static final String FIELDS = "template-fields";

  /** Documents the stub holds, by identifier. */
  private static final Map<String, ObjectNode> STORED = new ConcurrentHashMap<>();
  /** Every write the stub received, as "METHOD path" with the raw query appended after "?" when present. */
  private static final List<String> WRITES = new CopyOnWriteArrayList<>();
  /** Every revision the stub was asked for as an exact publication, by identifier. */
  private static final List<String> EXACT_READS = new CopyOnWriteArrayList<>();
  private static final AtomicInteger REVISIONS = new AtomicInteger();
  private static final Map<String, Integer> REVISION_OF = new ConcurrentHashMap<>();
  private static volatile JsonNode lastCreatedBody;
  private static volatile String lastCreatedId;
  /** The next create is stored, and answered with a body that has no name, so the graph refuses it. */
  private static volatile boolean nextCreateAnswersWithoutAName;

  private static HttpServer artifactServer;

  static {
    try {
      artifactServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    } catch (IOException e) {
      throw new IllegalStateException("Could not bind the stub artifact server", e);
    }
    artifactServer.createContext("/", ValueConstraintCopyCommandTest::handleArtifactRequest);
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
  private static FolderServiceSession strangerFolderSession;
  private static CedarFolderId strangerHomeFolderId;

  @BeforeAll
  public static void oneTimeSetUp() throws Exception {
    SERVER.before();
    cedarConfig = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    TestAuthUtil.installInMemoryUserService(cedarConfig);
    ownerAuth = TestAuthUtil.getTestUser1AuthHeader(cedarConfig);
    strangerAuth = TestAuthUtil.getTestUser2AuthHeader(cedarConfig);
    EmbeddedCedarNeo4j.seed(cedarConfig);

    AbstractResourceServerResource.injectServices(
        new NoOpNodeIndexingService(cedarConfig),
        new IndexUtils(cedarConfig).getNodeSearchingService(),
        ClassScopedSearchPermissionServices.open(cedarConfig));

    ownerFolderSession = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser1(cedarConfig)));
    homeFolderId = ownerFolderSession.findHomeFolderOf().getResourceId();
    strangerFolderSession = CedarDataServices.getInstance().getFolderServiceSession(
        CedarRequestContextFactory.fromUser(TestAuthUtil.getTestUser2(cedarConfig)));
    strangerHomeFolderId = strangerFolderSession.findHomeFolderOf().getResourceId();
  }

  @AfterAll
  public static void oneTimeTearDown() {
    switches(false, false);
    SERVER.after();
    artifactServer.stop(0);
  }

  @AfterEach
  public void restoreTheDeploymentSwitches() {
    switches(false, false);
    nextCreateAnswersWithoutAName = false;
  }

  // The embedded server shares one configuration for the life of the fork. Restore the configured values
  // after every case.
  private static void switches(boolean definitionWrites, boolean bindingWrites) {
    try {
      JsonMapper.MAPPER.updateValue(cedarConfig.getValueConstraintFeatures(),
          Map.of("definitionWrites", definitionWrites, "bindingWrites", bindingWrites));
    } catch (IOException ex) {
      throw new AssertionError(ex);
    }
  }

  // Value constraints

  @Test
  public void withDefinitionWritesDisabledACopyIsRefusedAndNothingIsWritten() throws Exception {
    String source = valueConstraint(ownerFolderSession, homeFolderId, "Disabled copy source", "0.0.1", BiboStatus.DRAFT,
        null);
    String before = STORED.get(source).toString();
    int writes = WRITES.size();

    HttpResponse<String> refused = copy(source, null, ownerAuth, "");

    assertRefused(refused, 403, "valueConstraintNotCreated");
    Assertions.assertEquals(writes, WRITES.size(), "a refused copy reached the artifact server: " + WRITES);
    Assertions.assertEquals(before, STORED.get(source).toString());
  }

  @Test
  public void aDraftIsCopiedAsTheFirstDraftOfANewSeries() throws Exception {
    switches(true, false);
    String source = valueConstraint(ownerFolderSession, homeFolderId, "Draft copy source", "0.0.1", BiboStatus.DRAFT,
        null);
    String before = STORED.get(source).toString();

    HttpResponse<String> copied = copy(source, null, ownerAuth, "");

    Assertions.assertEquals(201, copied.statusCode(), copied.body());
    String copyId = JsonMapper.STRICT_MAPPER.readTree(copied.body()).path("@id").asText();
    assertFreshSeries(source, copyId, "Copy of Draft copy source");
    Assertions.assertEquals("POST /" + VALUE_CONSTRAINTS + "?value_constraint_transition=copy", WRITES.get(WRITES.size() - 1),
        "a copy carries the verified internal copy request");
    Assertions.assertEquals(before, STORED.get(source).toString(), "the source must not change");
  }

  @Test
  public void aPublishedRevisionIsCopiedWithoutItsLineageOrPublication() throws Exception {
    switches(true, false);
    String predecessor = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    String source = valueConstraint(ownerFolderSession, homeFolderId, "Published copy source", "1.2.2",
        BiboStatus.PUBLISHED, predecessor);
    String before = STORED.get(source).toString();

    HttpResponse<String> copied = copy(source, null, ownerAuth, "");

    Assertions.assertEquals(201, copied.statusCode(), copied.body());
    String copyId = JsonMapper.STRICT_MAPPER.readTree(copied.body()).path("@id").asText();
    assertFreshSeries(source, copyId, "Copy of Published copy source");
    Assertions.assertEquals(STORED.get(source).path("_valueConstraints"), lastCreatedBody.path("_valueConstraints"),
        "the copy must carry the source's rules unchanged");
    Assertions.assertEquals(before, STORED.get(source).toString(), "the published source must not change");
    var sourceNode = (FolderServerSchemaArtifact) ownerFolderSession.findArtifactById(
        CedarArtifactId.build(source, CedarResourceType.VALUE_CONSTRAINT));
    Assertions.assertEquals(BiboStatus.PUBLISHED, sourceNode.getPublicationStatus());
  }

  @Test
  public void aChosenCopyIdIsUsedOnceAndAMalformedOneIsRefused() throws Exception {
    switches(true, false);
    String source = valueConstraint(ownerFolderSession, homeFolderId, "Chosen identity source", "0.0.1",
        BiboStatus.DRAFT, null);
    String chosen = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);

    HttpResponse<String> first = copy(source, chosen, ownerAuth, "");
    Assertions.assertEquals(201, first.statusCode(), first.body());
    Assertions.assertEquals(chosen, JsonMapper.STRICT_MAPPER.readTree(first.body()).path("@id").asText());
    Assertions.assertTrue(WRITES.contains("PUT /" + VALUE_CONSTRAINTS + "/" + chosen + "?value_constraint_transition=copy"), WRITES.toString());
    assertFreshSeries(source, chosen, "Copy of Chosen identity source");

    int writes = WRITES.size();
    assertRefused(copy(source, chosen, ownerAuth, ""), 409, "nodeAlreadyPresent");
    String collection = cedarConfig.getLinkedDataUtil().getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, "");
    for (String malformed : List.of(collection + "not-a-uuid",
        cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD), "copy-of-the-source")) {
      HttpResponse<String> refused = copy(source, malformed, ownerAuth, "");
      Assertions.assertEquals(400, refused.statusCode(), malformed + ": " + refused.body());
    }
    Assertions.assertEquals(writes, WRITES.size(), "a refused copy reached the artifact server: " + WRITES);
  }

  @Test
  public void aCallerWithoutAccessOrSendingAnInternalParameterIsRefused() throws Exception {
    switches(true, false);
    String source = valueConstraint(ownerFolderSession, homeFolderId, "Guarded copy source", "0.0.1",
        BiboStatus.DRAFT, null);
    int writes = WRITES.size();

    int stranger = copy(source, null, strangerAuth, "").statusCode();
    Assertions.assertTrue(Set.of(403, 404).contains(stranger), "a stranger's copy answered " + stranger);

    assertRefused(copy(source, null, ownerAuth, "?value_constraint_transition=successor"), 400, "invalidInput");
    assertRefused(copy(source, null, ownerAuth, "?resolve_bindings=true"), 400, "invalidInput");

    Assertions.assertEquals(writes, WRITES.size(), "a refused copy reached the artifact server: " + WRITES);
  }

  @Test
  public void aComposedValueConstraintIsCopiedWhenTheCallerMayReadEveryReferenceItNames() throws Exception {
    switches(true, false);
    String hidden = publishedCoded(strangerFolderSession, strangerHomeFolderId, "Stranger's private leaf",
        classOperand("9000001"));
    String parent = publishedCoded(ownerFolderSession, homeFolderId, "Readable parent", reference(hidden));
    String source = publishedCoded(ownerFolderSession, homeFolderId, "Composite copy source", reference(parent));
    EXACT_READS.clear();

    HttpResponse<String> copied = copy(source, null, ownerAuth, "");

    Assertions.assertEquals(201, copied.statusCode(), copied.body());
    String copyId = JsonMapper.STRICT_MAPPER.readTree(copied.body()).path("@id").asText();
    assertFreshSeries(source, copyId, "Copy of Composite copy source");
    Assertions.assertEquals(STORED.get(source).get("_valueConstraints"), STORED.get(copyId).get("_valueConstraints"),
        "the copy keeps its references");
    Assertions.assertEquals(List.of(hidden), EXACT_READS,
        "only the dependency the copy does not name is read as its exact publication");
  }

  @Test
  public void aCopyThatWouldNameAPrivateRevisionIsRefusedAndNothingIsWritten() throws Exception {
    switches(true, false);
    String hidden = publishedCoded(strangerFolderSession, strangerHomeFolderId, "Stranger's private target",
        classOperand("9000002"));
    String source = publishedCoded(ownerFolderSession, homeFolderId, "Refers to a private target", reference(hidden));
    int writes = WRITES.size();
    EXACT_READS.clear();

    HttpResponse<String> refused = copy(source, null, ownerAuth, "");

    assertRefused(refused, 403, "valueConstraintNotCreated");
    Assertions.assertEquals("dependency-unavailable",
        JsonMapper.STRICT_MAPPER.readTree(refused.body()).path("errorReasonKey").asText());
    Assertions.assertFalse(refused.body().contains(hidden), "the refusal names the hidden revision");
    Assertions.assertEquals(List.of(), EXACT_READS, "a copied reference is a new use, read under the caller");
    Assertions.assertEquals(writes, WRITES.size(), "a refused copy reached the artifact server: " + WRITES);
  }

  @Test
  public void aFieldBoundToAReadableComposedDefinitionCarriesItsPrivateDependencies() throws Exception {
    switches(false, true);
    String hidden = publishedCoded(strangerFolderSession, strangerHomeFolderId, "Stranger's private dependency",
        classOperand("9000003"));
    String parent = publishedCoded(ownerFolderSession, homeFolderId, "Readable composed parent", reference(hidden));
    EXACT_READS.clear();

    HttpResponse<String> created = createField(boundControlledTermField(parent), ownerAuth);

    Assertions.assertEquals(201, created.statusCode(), created.body());
    String fieldId = JsonMapper.STRICT_MAPPER.readTree(created.body()).path("@id").asText();
    JsonNode rules = STORED.get(fieldId).get("_valueConstraints");
    Assertions.assertEquals("http://purl.obolibrary.org/obo/CL_9000003",
        rules.at("/values/0/resolved/values/0/termIri").asText(), "the snapshot is self-contained: " + rules);
    Assertions.assertEquals(List.of(hidden), EXACT_READS, "the private dependency is read as its exact publication");
    Assertions.assertTrue(WRITES.get(WRITES.size() - 1).endsWith("?resolve_bindings=true"), WRITES.toString());

    // Bound directly, the same private revision is not available to the caller.
    int writes = WRITES.size();
    HttpResponse<String> refused = createField(boundControlledTermField(hidden), ownerAuth);
    Assertions.assertEquals(403, refused.statusCode(), refused.body());
    Assertions.assertEquals("dependency-unavailable",
        JsonMapper.STRICT_MAPPER.readTree(refused.body()).path("errorReasonKey").asText());
    Assertions.assertEquals(writes, WRITES.size(), "a refused field reached the artifact server: " + WRITES);
  }

  @Test
  public void aCopyTheGraphDoesNotRegisterIsRemovedFromTheArtifactServer() throws Exception {
    switches(true, false);
    String source = valueConstraint(ownerFolderSession, homeFolderId, "Compensated copy source", "0.0.1",
        BiboStatus.DRAFT, null);
    nextCreateAnswersWithoutAName = true;

    HttpResponse<String> failed = copy(source, null, ownerAuth, "");

    Assertions.assertTrue(failed.statusCode() >= 500, failed.statusCode() + ": " + failed.body());
    String stored = lastCreatedId;
    Assertions.assertNotNull(stored, "the copy never reached the artifact server");
    Assertions.assertTrue(WRITES.contains("DELETE /" + VALUE_CONSTRAINTS + "/" + stored),
        "the unregistered copy was not removed: " + WRITES);
    Assertions.assertFalse(STORED.containsKey(stored));
    Assertions.assertNull(ownerFolderSession.findArtifactById(
        CedarArtifactId.build(stored, CedarResourceType.VALUE_CONSTRAINT)));
  }

  // Bound fields

  @Test
  public void aFieldThatBindsNothingIsCopiedAsBeforeAndIgnoresTheCallersQuery() throws Exception {
    String field = field(plainFieldDocument("Plain copied field"));

    HttpResponse<String> copied = copy(field, null, ownerAuth, "?resolve_bindings=true");

    Assertions.assertEquals(201, copied.statusCode(), copied.body());
    Assertions.assertEquals("POST /" + FIELDS, WRITES.get(WRITES.size() - 1),
        "a copy that binds nothing must not carry the binding parameter");
  }

  @Test
  public void withBindingWritesDisabledABoundFieldIsNotCopied() throws Exception {
    String constraint = publishedValueConstraint(ownerFolderSession, homeFolderId, "Disabled binding source");
    String field = field(boundFieldDocument(constraint));
    int writes = WRITES.size();

    HttpResponse<String> refused = copy(field, null, ownerAuth, "");

    Assertions.assertEquals(403, refused.statusCode(), refused.body());
    Assertions.assertTrue(refused.body().contains("bindingWritesDisabled"), refused.body());
    Assertions.assertEquals(writes, WRITES.size(), "a refused copy reached the artifact server: " + WRITES);
  }

  @Test
  void copyingABooleanFieldPreservesItsPinnedSourceAndFalseDefault() throws Exception {
    switches(false, true);
    String id = publishedValueConstraint(ownerFolderSession, homeFolderId, "Binary observation");
    STORED.get(id).putObject("_valueConstraints").put("datatype", "xsd:boolean");
    String yaml = """
        type: boolean-field
        name: Frozen
        constraint:
          id: %s
          version: 0.0.1
        default: false
        """.formatted(id);
    SchemaBindingWrite write = new SchemaBindingWrite(key -> STORED.get(key));
    String original = field((ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        write.prepare(CedarResourceType.FIELD, yaml, true, true, null)));
    HttpResponse<String> copied = copy(original, null, ownerAuth, "");
    Assertions.assertEquals(201, copied.statusCode(), copied.body());
    Assertions.assertEquals("POST /" + FIELDS + "?resolve_bindings=true", WRITES.get(WRITES.size() - 1));
    Assertions.assertEquals(STORED.get(original).path("_valueConstraintRef"), lastCreatedBody.path("_valueConstraintRef"));
    Assertions.assertEquals(JsonMapper.STRICT_MAPPER.readTree("false"), lastCreatedBody.at("/_valueConstraints/defaultValue"));
  }

  @Test
  public void anAuthorizedBoundFieldIsCopiedWithTheResourceServersBindingParameter() throws Exception {
    switches(false, true);
    String constraint = publishedValueConstraint(ownerFolderSession, homeFolderId, "Readable binding source");
    String field = field(boundFieldDocument(constraint));

    HttpResponse<String> copied = copy(field, null, ownerAuth, "");

    Assertions.assertEquals(201, copied.statusCode(), copied.body());
    Assertions.assertEquals("POST /" + FIELDS + "?resolve_bindings=true", WRITES.get(WRITES.size() - 1));
    Assertions.assertEquals(STORED.get(field).path("_valueConstraintRef"), lastCreatedBody.path("_valueConstraintRef"),
        "the copy must keep the exact binding");
    Assertions.assertEquals(STORED.get(field).path("_valueConstraints"), lastCreatedBody.path("_valueConstraints"),
        "the copy must keep the verified rules");
  }

  @Test
  public void aBoundFieldIsNotCopiedByACallerWhoMayNotUseItsConstraint() throws Exception {
    switches(false, true);
    String constraint = publishedValueConstraint(strangerFolderSession, strangerHomeFolderId, "Hidden binding source");
    String field = field(boundFieldDocument(constraint));
    int writes = WRITES.size();

    HttpResponse<String> refused = copy(field, null, ownerAuth, "");

    Assertions.assertEquals(403, refused.statusCode(), refused.body());
    Assertions.assertFalse(refused.body().contains("Hidden binding source"), "the refusal names the hidden source");
    Assertions.assertEquals(writes, WRITES.size(), "a refused copy reached the artifact server: " + WRITES);
  }

  @Test
  public void aBoundFieldWhoseSnapshotDiffersFromItsConstraintIsNotCopied() throws Exception {
    switches(false, true);
    String constraint = publishedValueConstraint(ownerFolderSession, homeFolderId, "Tampered binding source");
    ObjectNode tampered = boundFieldDocument(constraint);
    ((ObjectNode) tampered.path("_valueConstraints")).put("maxLength", 99);
    String field = field(tampered);
    int writes = WRITES.size();

    HttpResponse<String> refused = copy(field, null, ownerAuth, "");

    Assertions.assertEquals(400, refused.statusCode(), refused.body());
    Assertions.assertEquals(writes, WRITES.size(), "a refused copy reached the artifact server: " + WRITES);
  }

  @Test
  public void aBoundFieldCopyRefusesTheCallersInternalParameter() throws Exception {
    switches(false, true);
    String constraint = publishedValueConstraint(ownerFolderSession, homeFolderId, "Parameter binding source");
    String field = field(boundFieldDocument(constraint));
    int writes = WRITES.size();

    assertRefused(copy(field, null, ownerAuth, "?resolve_bindings=true"), 400, "invalidInput");
    Assertions.assertEquals(writes, WRITES.size(), "a refused copy reached the artifact server: " + WRITES);
  }

  // Assertions

  private static void assertFreshSeries(String source, String copyId, String name) {
    Assertions.assertNotEquals(source, copyId, "the copy must have its own identity");
    ObjectNode stored = STORED.get(copyId);
    Assertions.assertNotNull(stored, "the copy was not stored");
    Assertions.assertEquals("0.0.1", stored.path("pav:version").asText());
    Assertions.assertEquals("bibo:draft", stored.path("bibo:status").asText());
    Assertions.assertFalse(stored.hasNonNull("pav:previousVersion"), "the copy kept a predecessor: " + stored);
    Assertions.assertEquals(source, stored.path("pav:derivedFrom").asText(), "the copy records its source");
    Assertions.assertEquals(name, stored.path("schema:name").asText());

    var node = (FolderServerSchemaArtifact) ownerFolderSession.findArtifactById(
        CedarArtifactId.build(copyId, CedarResourceType.VALUE_CONSTRAINT));
    Assertions.assertNotNull(node, "the copy was not registered in the graph");
    Assertions.assertEquals(CedarResourceType.VALUE_CONSTRAINT, node.getType());
    Assertions.assertEquals("0.0.1", node.getVersion().getValue());
    Assertions.assertEquals(BiboStatus.DRAFT, node.getPublicationStatus());
    Assertions.assertNull(node.getPreviousVersion(), "the copy's graph node has a predecessor");
  }

  private static void assertRefused(HttpResponse<String> answer, int status, String errorKey) throws IOException {
    Assertions.assertEquals(status, answer.statusCode(), answer.body());
    Assertions.assertEquals(errorKey, JsonMapper.STRICT_MAPPER.readTree(answer.body()).path("errorKey").asText(),
        answer.body());
  }

  // Fixtures

  private static final String VALUE_CONSTRAINT_YAML = """
      type: value-constraint
      name: Specimen identifier
      description: Study specimen codes begin with SP-.
      datatype: xsd:string
      minLength: 6
      maxLength: 16
      regex: '^SP-[A-Z0-9]+$'
      """;

  /** A value constraint in both stores, in the folder of the given session's user. */
  private static String valueConstraint(FolderServiceSession session, CedarFolderId folder, String name,
                                        String version, BiboStatus status, String predecessor) throws IOException {
    String id = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode document = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(
        ArtifactYamlTranscoder.yamlToJsonString(VALUE_CONSTRAINT_YAML, CedarResourceType.VALUE_CONSTRAINT));
    document.put("@id", id).put("schema:name", name).put("pav:version", version).put("bibo:status", status.getValue());
    if (predecessor != null) {
      document.put("pav:previousVersion", predecessor);
    }
    STORED.put(id, document);
    register(session, folder, CedarResourceType.VALUE_CONSTRAINT, id, name, version, status);
    return id;
  }

  private static String publishedValueConstraint(FolderServiceSession session, CedarFolderId folder, String name)
      throws IOException {
    return valueConstraint(session, folder, name, "0.0.1", BiboStatus.PUBLISHED, null);
  }

  /** A published coded value constraint at 0.0.1 in both stores, with this one operand. */
  private static String publishedCoded(FolderServiceSession session, CedarFolderId folder, String name,
                                       ObjectNode operand) throws IOException {
    String id = publishedValueConstraint(session, folder, name);
    STORED.get(id).putObject("_valueConstraints").put("datatype", "iri").putArray("values").add(operand);
    return id;
  }

  private static ObjectNode classOperand(String code) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "class").put("sourceAcronym", "CL")
        .put("termIri", "http://purl.obolibrary.org/obo/CL_" + code).put("termType", "class")
        .put("termLabel", "cell " + code);
  }

  private static ObjectNode reference(String id) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("type", "reference").put("id", id)
        .put("version", STORED.get(id).path("pav:version").asText());
  }

  private static ObjectNode plainFieldDocument(String name) throws IOException {
    return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(ArtifactYamlTranscoder.yamlToJsonString(
        "type: text-field\nname: " + name + "\n", CedarResourceType.FIELD));
  }

  /** A text field bound to the published constraint, with the rules the library projects from it. */
  private static ObjectNode boundFieldDocument(String constraint) throws IOException {
    ValueConstraintArtifact revision = new JsonValueConstraintReader().readValueConstraintArtifact(STORED.get(constraint));
    String yaml = "type: text-field\nname: Specimen ID at collection\n"
        + "description: Enter the identifier on the collection tube.\n"
        + "constraint:\n  id: " + constraint + "\n  version: " + STORED.get(constraint).path("pav:version").asText()
        + "\n";
    String json = ArtifactYamlTranscoder.yamlToJsonString(yaml, CedarResourceType.FIELD, null,
        uri -> constraint.equals(uri.toString()) ? Optional.of(revision) : Optional.empty(),
        (org.metadatacenter.artifacts.model.core.SchemaArtifact) null);
    ObjectNode field = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(json);
    Assertions.assertTrue(field.has("_valueConstraintRef"), "the fixture is not bound: " + field);
    return field;
  }

  /** A draft field in both stores, in the owner's home folder. */
  private static String field(ObjectNode document) {
    String id = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD);
    document.put("@id", id).put("pav:version", "0.0.1").put("bibo:status", "bibo:draft");
    STORED.put(id, document);
    register(ownerFolderSession, homeFolderId, CedarResourceType.FIELD, id, document.path("schema:name").asText(),
        "0.0.1", BiboStatus.DRAFT);
    return id;
  }

  private static void register(FolderServiceSession session, CedarFolderId folder, CedarResourceType type, String id,
                               String name, String version, BiboStatus status) {
    FolderServerArtifact node = GraphDbObjectBuilder.forResourceType(type, CedarArtifactId.build(id, type), name,
        "Copy command fixture", null, ResourceVersion.forValue(version), status);
    if (node instanceof FolderServerSchemaArtifact schemaArtifact) {
      boolean published = status == BiboStatus.PUBLISHED;
      schemaArtifact.setLatestVersion(true);
      schemaArtifact.setLatestDraftVersion(!published);
      schemaArtifact.setLatestPublishedVersion(published);
    }
    Assertions.assertNotNull(session.createResourceAsChildOfId(node, folder), "the fixture was not registered");
  }

  private static String boundControlledTermField(String constraint) {
    return "type: controlled-term-field\nname: Cell type\ndescription: The cell type observed.\nconstraint:\n  id: "
        + constraint + "\n  version: " + STORED.get(constraint).path("pav:version").asText() + "\n";
  }

  private static HttpResponse<String> createField(String yaml, String auth) throws Exception {
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/" + FIELDS + "?folder_id="
            + java.net.URLEncoder.encode(homeFolderId.getId(), StandardCharsets.UTF_8)))
        .header("Content-Type", "application/yaml")
        .header("Accept", "application/json")
        .header("Authorization", auth)
        .POST(HttpRequest.BodyPublishers.ofString(yaml)).build();
    return TestHttpClient.send(request);
  }

  private static HttpResponse<String> copy(String source, String copyId, String auth, String query) throws Exception {
    ObjectNode body = JsonMapper.STRICT_MAPPER.createObjectNode()
        .put("@id", source)
        .put("targetFolderId", homeFolderId.getId())
        .put("nameTemplate", "Copy of {{name}}");
    if (copyId != null) {
      body.put("copyId", copyId);
    }
    HttpRequest.Builder request = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + SERVER.getLocalPort() + "/command/copy-artifact-to-folder" + query))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json");
    if (auth != null) {
      request.header("Authorization", auth);
    }
    return TestHttpClient.send(request.POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
  }

  // The stub artifact server: value constraints and fields, stored by identifier

  private static void handleArtifactRequest(HttpExchange exchange) throws IOException {
    byte[] requestBody = exchange.getRequestBody().readAllBytes();
    String method = exchange.getRequestMethod();
    String path = exchange.getRequestURI().getRawPath();
    String query = exchange.getRequestURI().getRawQuery();
    CedarResourceType type = path.startsWith("/" + VALUE_CONSTRAINTS) ? CedarResourceType.VALUE_CONSTRAINT
        : path.startsWith("/" + FIELDS) ? CedarResourceType.FIELD : null;
    if (type == null) {
      if (!"GET".equals(method)) {
        WRITES.add(method + " " + path + (query == null ? "" : "?" + query));
      }
      exchange.sendResponseHeaders(404, -1);
      exchange.close();
      return;
    }
    String collection = "/" + type.getPrefix();
    String named = path.length() > collection.length() + 1 ? path.substring(collection.length() + 1) : null;
    String id = named == null ? null : cedarConfig.getLinkedDataUtil().resolveResourceId(type,
        URLDecoder.decode(named, StandardCharsets.UTF_8));
    if (!"GET".equals(method)) {
      // Recorded by decoded identifier, so a case need not know how the resource server encodes it.
      WRITES.add(method + " " + collection + (id == null ? "" : "/" + id) + (query == null ? "" : "?" + query));
    }

    if ("POST".equals(method) && id == null) {
      ObjectNode created = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody);
      String minted = cedarConfig.getLinkedDataUtil().buildNewLinkedDataId(type);
      created.put("@id", minted);
      create(exchange, minted, created);
      return;
    }
    if ("PUT".equals(method) && id != null && exchange.getRequestHeaders().getFirst("If-Match") == null) {
      if (STORED.containsKey(id)) {
        exchange.sendResponseHeaders(412, -1);
        exchange.close();
        return;
      }
      create(exchange, id, (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(requestBody));
      return;
    }
    if ("GET".equals(method) && id != null && query != null && query.startsWith("exact_version=")) {
      // As the artifact server does: only the published revision at exactly that version.
      EXACT_READS.add(id);
      String version = URLDecoder.decode(query.substring("exact_version=".length()), StandardCharsets.UTF_8);
      ObjectNode stored = STORED.get(id);
      if (stored != null && "bibo:published".equals(stored.path("bibo:status").asText())
          && version.equals(stored.path("pav:version").asText())) {
        respond(exchange, 200, stored, null);
      } else {
        exchange.sendResponseHeaders(404, -1);
        exchange.close();
      }
      return;
    }
    if ("GET".equals(method) && id != null && STORED.containsKey(id)) {
      respond(exchange, 200, STORED.get(id), null);
      return;
    }
    if ("DELETE".equals(method) && id != null && STORED.remove(id) != null) {
      REVISION_OF.remove(id);
      exchange.sendResponseHeaders(204, -1);
      exchange.close();
      return;
    }
    exchange.sendResponseHeaders(404, -1);
    exchange.close();
  }

  private static void create(HttpExchange exchange, String id, ObjectNode created) throws IOException {
    lastCreatedBody = created.deepCopy();
    lastCreatedId = id;
    STORED.put(id, created);
    REVISION_OF.put(id, REVISIONS.incrementAndGet());
    ObjectNode answer = created;
    if (nextCreateAnswersWithoutAName) {
      nextCreateAnswersWithoutAName = false;
      answer = created.deepCopy();
      answer.remove("schema:name");
    }
    respond(exchange, 201, answer, id);
  }

  private static void respond(HttpExchange exchange, int status, JsonNode body, String location) throws IOException {
    byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    // A stored document keeps one revision until it is replaced, as on the artifact server.
    Integer revision = REVISION_OF.computeIfAbsent(body.path("@id").asText(), ignored -> REVISIONS.incrementAndGet());
    exchange.getResponseHeaders().set("ETag", "\"" + revision + "\"");
    if (location != null) {
      exchange.getResponseHeaders().set("Location", location);
    }
    exchange.sendResponseHeaders(status, payload.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(payload);
    }
  }
}
