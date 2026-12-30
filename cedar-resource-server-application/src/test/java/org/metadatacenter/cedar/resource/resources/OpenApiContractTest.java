package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiContractTest {

  private static final String RESOURCE_LIST = "#/components/schemas/ResourceListResponse";

  @Test
  void discoveryIncludesValueConstraintsAndCreationExamplesUseBooleanScalars() throws IOException {
    JsonNode spec = readSpec();
    for (String name : new String[]{"ResourceSummary", "FilesystemResourceRecord", "OpenResourceSummary"}) {
      assertEnum(spec.at("/components/schemas/" + name + "/properties/resourceType"),
          "folder", "field", "element", "template", "instance", "value-constraint");
    }
    for (String path : new String[]{"template-fields", "value-constraints", "template-instances"}) {
      String example = spec.at("/paths/~1" + path + "/post/requestBody/description").asText();
      assertTrue(example.contains("xsd:boolean"), example);
      if (path.equals("template-fields")) assertTrue(example.contains("default: false"), example);
      if (path.equals("template-instances")) assertTrue(example.contains("\"@value\":false"), example);
    }
  }

  @Test
  void searchAndFolderListingsPublishTheirEnvelope() throws IOException {
    JsonNode spec = readSpec();
    assertResponseSchema(spec, "/search", RESOURCE_LIST);
    assertResponseSchema(spec, "/search-deep", RESOURCE_LIST);
    assertResponseSchema(spec, "/folders/{id}/contents", RESOURCE_LIST);

    JsonNode envelope = spec.at("/components/schemas/ResourceListResponse");
    assertTrue(envelope.path("additionalProperties").asBoolean());
    for (String property : new String[]{"resources", "pathInfo", "totalCount", "currentOffset", "paging",
        "continuation", "nodeListQueryType", "categoryName", "categoryPath", "request", "@context"}) {
      assertTrue(envelope.path("properties").has(property), "missing response property " + property);
    }
  }

  /**
   * Every request body says whether it is closed or open, so a client can tell a property the
   * endpoint refuses from one it accepts, and a new endpoint cannot leave the question unanswered.
   * A command or options body is closed. An artifact document is open, because the properties of a
   * template or instance are the model's and the artifact server is what validates them.
   */
  @Test
  void everyRequestBodyDeclaresWhetherItIsClosed() throws IOException {
    JsonNode spec = readSpec();
    JsonNode schemas = spec.at("/components/schemas");
    Set<String> openByDesign = Set.of("ArtifactDocument", "SchemaArtifactDocument",
        "InstanceArtifactDocument", "ValueConstraintDocument");

    Set<String> requestSchemas = new TreeSet<>();
    spec.at("/paths").forEach(path -> path.forEach(operation -> {
      JsonNode content = operation.at("/requestBody/content");
      content.forEach(mediaType -> {
        String ref = mediaType.at("/schema/$ref").asText("");
        if (!ref.isEmpty()) {
          String name = ref.substring(ref.lastIndexOf('/') + 1);
          JsonNode schema = schemas.path(name);
          if (schema.has("oneOf") && schema.path("oneOf").isArray()) {
            schema.path("oneOf").forEach(branch -> {
              String branchRef = branch.path("$ref").asText("");
              if (!branchRef.isEmpty()) {
                requestSchemas.add(branchRef.substring(branchRef.lastIndexOf('/') + 1));
              }
            });
          } else {
            requestSchemas.add(name);
          }
        }
      });
    }));
    assertFalse(requestSchemas.isEmpty(), "the spec should declare request schemas");

    for (String name : requestSchemas) {
      JsonNode declaration = schemas.path(name).path("additionalProperties");
      assertFalse(declaration.isMissingNode(),
          name + " must state whether it accepts properties it does not declare");
      if (openByDesign.contains(name)) {
        assertTrue(declaration.asBoolean(), name + " carries model-defined properties and stays open");
      } else {
        assertFalse(declaration.asBoolean(true), name + " is a command or options body and must be closed");
      }
    }
  }

  @Test
  void permissionVocabularyIsPublishedAsAnExplicitContract() throws IOException {
    JsonNode schemas = readSpec().at("/components/schemas");

    assertEnum(schemas.path("ResourceRole"), "viewer", "editor", "manager");
    assertEnum(schemas.path("ResourceCapability"),
        "readResource", "listFolderContents", "updateResource", "createInFolder",
        "copyIntoFolder", "moveIntoFolder", "deleteResource", "manageGrants",
        "moveResource", "manageOpenView", "transferOwnership");
    assertEnum(schemas.path("ResourceAction"),
        "copyFromResource", "createDraft", "publish", "submit", "populate",
        "enableOpenView", "disableOpenView");

    JsonNode permissions = schemas.path("CurrentUserResourcePermissions");
    // A role is the shared vocabulary or null. OpenAPI 3.0 admits null only beside a type, so the null is a
    // second branch of its own rather than a nullable without a type, which validators refuse to compile.
    assertEquals("#/components/schemas/ResourceRole",
        permissions.at("/properties/role/anyOf/0/$ref").asText());
    assertNullBranch(permissions.at("/properties/role/anyOf/1"));
    assertEquals("#/components/schemas/ResourceCapability",
        permissions.at("/properties/capabilities/items/$ref").asText());
    assertEquals("#/components/schemas/ResourceAction",
        permissions.at("/properties/availableActions/items/$ref").asText());

    assertEnum(schemas.path("CategoryRole"), "viewer", "classifier", "editor", "manager");
    assertEnum(schemas.path("CategoryCapability"),
        "readCategory", "attachCategory", "detachCategory", "updateCategory",
        "createChildCategory", "deleteCategory", "manageGrants", "moveCategory",
        "transferOwnership");
    JsonNode categoryPermissions = schemas.path("CurrentUserCategoryPermissions");
    assertEquals("#/components/schemas/CategoryRole",
        categoryPermissions.at("/properties/role/anyOf/0/$ref").asText());
    assertNullBranch(categoryPermissions.at("/properties/role/anyOf/1"));
    assertEquals("#/components/schemas/CategoryCapability",
        categoryPermissions.at("/properties/capabilities/items/$ref").asText());

    assertEquals("#/components/schemas/CategoryRole",
        schemas.at("/CategoryUserGrant/properties/role/$ref").asText());
    assertEquals("#/components/schemas/CategoryRole",
        schemas.at("/CategoryGroupGrant/properties/role/$ref").asText());
    assertEquals("#/components/schemas/CategoryUserGrant",
        schemas.at("/CategoryPermissions/properties/userPermissions/items/$ref").asText());
    assertEquals("#/components/schemas/CategoryGroupGrant",
        schemas.at("/CategoryPermissions/properties/groupPermissions/items/$ref").asText());

    JsonNode categoryAclPath = readSpec().at("/paths/~1categories~1{id}~1permissions");
    assertEquals("#/components/schemas/CategoryPermissions",
        categoryAclPath.at("/get/responses/200/content/application~1json/schema/$ref").asText());
    assertEquals("#/components/schemas/CategoryAclUpdateRequest",
        categoryAclPath.at("/put/requestBody/content/application~1json/schema/$ref").asText());
    assertEquals("#/components/schemas/CategoryPermissions",
        categoryAclPath.at("/put/responses/200/content/application~1json/schema/$ref").asText());
  }

  /**
   * A recursive folder deletion documents every answer it gives, each refusal in the shared error body.
   * A refused confirmation still reports its outcome, and the document says where. It also says that a
   * confirmation whose repeated inventory could not be completed carries none.
   */
  @Test
  void recursiveFolderDeletionDocumentsEveryAnswer() throws IOException {
    JsonNode path = readSpec().at("/paths/~1folders~1{id}~1deletion");
    assertAnswers(path.path("get"), "#/components/schemas/Plan",
        "400", "401", "403", "404", "406", "409", "429", "500", "503");
    assertAnswers(path.path("post"), "#/components/schemas/Outcome",
        "400", "401", "403", "404", "406", "409", "415", "429", "500", "503");
    String conflict = path.at("/post/responses/409/description").asText();
    assertTrue(conflict.contains("objects.outcome"), conflict);
    assertTrue(conflict.contains("could not be completed") && conflict.contains("carries no outcome"), conflict);
  }

  /**
   * An inclusion subgraph update documents every answer it gives, each refusal in the shared error body.
   * A partly refused update still reports what became of each target, and the document says where.
   */
  @Test
  void inclusionSubgraphUpdateDocumentsEveryAnswer() throws IOException {
    JsonNode operation = readSpec().at("/paths/~1command~1update-inclusion-subgraph/post");
    assertAnswers(operation, "#/components/schemas/InclusionSubgraphUpdateReport",
        "400", "401", "403", "404", "406", "415", "429", "500", "502", "503");
    assertTrue(operation.at("/responses/502/description").asText().contains("objects.report"),
        operation.at("/responses/502").toString());
  }

  /**
   * A search by template lists the template's instances and refuses every selector and filter it cannot apply. The
   * parameter says which, on every route that takes it, so a client learns of a refusal before it meets one.
   */
  @Test
  void searchByTemplateStatesItsRefusals() throws IOException {
    Set<String> routes = new TreeSet<>();
    readSpec().path("paths").fields().forEachRemaining(path -> path.getValue().forEach(operation ->
        operation.path("parameters").forEach(parameter -> {
          if ("is_based_on".equals(parameter.path("name").asText())) {
            routes.add(path.getKey());
            String description = parameter.path("description").asText();
            for (String refused : new String[]{"'q'", "'resource_types'", "'id'", "'sharing'", "'mode'",
                "'category_id'", "'version'", "'publication_status'", "'all'"}) {
              assertTrue(description.contains(refused),
                  path.getKey() + " does not name " + refused + ": " + description);
            }
          }
        })));
    assertEquals(Set.of("/search", "/search-deep"), routes);
  }

  private static void assertAnswers(JsonNode operation, String success, String... refusals) {
    JsonNode responses = operation.path("responses");
    Set<String> documented = new TreeSet<>();
    responses.fieldNames().forEachRemaining(documented::add);
    Set<String> expected = new TreeSet<>(Set.of(refusals));
    expected.add("200");
    assertEquals(expected, documented);
    assertEquals(success, responses.at("/200/content/application~1json/schema/$ref").asText());
    for (String status : refusals) {
      assertEquals("#/components/schemas/CedarError",
          responses.at("/" + status + "/content/application~1json/schema/$ref").asText(), status);
      assertFalse(responses.path(status).path("description").asText().isBlank(), status);
    }
  }

  private static void assertNullBranch(JsonNode branch) {
    assertTrue(branch.has("type"), "a null branch states a type: " + branch);
    assertTrue(branch.path("nullable").asBoolean(), branch.toString());
    assertEquals("[null]", branch.path("enum").toString());
  }

  /**
   * A value constraint is documented as one wherever it is read or written, and with what its GET accepts: the
   * exact published version and a conditional request. Search documents its datatype filter and the datatype a
   * value-constraint summary carries.
   */
  @Test
  void valueConstraintRoutesPublishTheValueConstraintSchemaAndTheirSelectors() throws IOException {
    JsonNode spec = readSpec();
    String document = "#/components/schemas/ValueConstraintDocument";
    for (String path : new String[]{"/value-constraints/{id}", "/value-constraints/{id}/download",
        "/open/value-constraints/{id}", "/open/value-constraints/{id}/download"}) {
      String response = path.startsWith("/open/") ? "StoredValueConstraint" : "ValueConstraintRead";
      assertEquals("#/components/schemas/" + response, spec.path("paths").path(path).path("get").path("responses").path("200").path("content")
          .path("application/json").path("schema").path("$ref").asText(), path);
    }
    assertEquals("#/components/schemas/StoredValueConstraint",
        spec.at("/paths/~1value-constraints/post/responses/201/content/application~1json/schema/$ref").asText());
    assertEquals("#/components/schemas/PublishedValueConstraintRecord",
        spec.at("/paths/~1value-constraints~1{id}~1publication/patch/responses/200/content/application~1json/schema/$ref").asText());
    spec.at("/components/schemas/ValueConstraintDocument/required").forEach(key -> assertFalse("@id".equals(key.asText())));
    assertEquals(document, spec.at("/paths/~1value-constraints/post/requestBody/content/application~1json/schema/$ref")
        .asText());
    assertEquals(document, spec.at("/paths/~1value-constraints~1{id}/put/requestBody/content/application~1json/schema/$ref")
        .asText());
    assertEquals("[\"https://schema.metadatacenter.org/core/ValueConstraint\"]",
        spec.at("/components/schemas/ValueConstraintDocument/properties/@type/enum").toString());

    JsonNode get = spec.at("/paths/~1value-constraints~1{id}/get");
    Set<String> parameters = new TreeSet<>();
    get.path("parameters").forEach(parameter -> parameters.add(parameter.path("name").asText()));
    assertTrue(parameters.containsAll(Set.of("exact_version", "If-None-Match", "format", "compact")), parameters.toString());
    assertTrue(get.path("responses").has("304"));

    for (String path : new String[]{"/search", "/search-deep"}) {
      Set<String> names = new TreeSet<>();
      spec.path("paths").path(path).path("get").path("parameters")
          .forEach(parameter -> names.add(parameter.path("name").asText()));
      assertTrue(names.contains("datatype"), path + ": " + names);
    }
    assertEquals("string", spec.at("/components/schemas/ResourceSummary/properties/datatype/type").asText());
  }

  /** Every read of a template, element, field or instance answers a conditional request as a value constraint's does. */
  @Test
  void everyArtifactReadDocumentsItsConditionalRequest() throws IOException {
    JsonNode spec = readSpec();
    for (String path : new String[]{"/templates/{id}", "/template-elements/{id}", "/template-fields/{id}",
        "/template-instances/{id}", "/value-constraints/{id}"}) {
      JsonNode get = spec.path("paths").path(path).path("get");
      Set<String> names = new TreeSet<>();
      get.path("parameters").forEach(parameter -> names.add(parameter.path("in").asText() + ":"
          + parameter.path("name").asText()));
      assertTrue(names.contains("header:If-None-Match"), path + ": " + names);
      assertTrue(get.path("responses").has("304"), path);
    }
  }

  /**
   * The open expansion documents its numbers and flag as numbers and a flag, although it reads them as text so that
   * openness is decided first.
   */
  @Test
  void theOpenExpansionDocumentsTypedParameters() throws IOException {
    JsonNode get = readSpec().at("/paths/~1open~1value-constraints~1{id}~1expand/get");
    java.util.Map<String, String> types = new java.util.HashMap<>();
    get.path("parameters").forEach(parameter -> types.put(parameter.path("name").asText(),
        parameter.at("/schema/type").asText()));
    assertEquals("integer", types.get("limit"));
    assertEquals("integer", types.get("count"));
    assertEquals("integer", types.get("offset"));
    assertEquals("boolean", types.get("activeOnly"));
  }

  /** The shared details and report schemas, and every other response schema, compile under a strict validator. */
  @Test
  void everyResponseSchemaCompiles() throws IOException {
    org.metadatacenter.util.test.OpenApiResponseContract.ofService(OpenApiContractTest.class)
        .assertEveryResponseSchemaCompiles();
  }

  private static void assertEnum(JsonNode schema, String... expectedValues) {
    assertEquals(java.util.Set.of(expectedValues),
        java.util.stream.StreamSupport.stream(schema.path("enum").spliterator(), false)
            .map(JsonNode::asText)
            .collect(java.util.stream.Collectors.toSet()));
  }

  private static void assertResponseSchema(JsonNode spec, String path, String expectedRef) {
    assertEquals(expectedRef,
        spec.path("paths").path(path).path("get").path("responses").path("200")
            .path("content").path("application/json").path("schema").path("$ref").asText());
  }

  private static JsonNode readSpec() throws IOException {
    try (InputStream input = OpenApiContractTest.class.getResourceAsStream("/assets/swagger-api/swagger.json")) {
      assertNotNull(input, "generated OpenAPI document");
      return JsonMapper.STRICT_MAPPER.readTree(input);
    }
  }

  @Test
  void valueConstraintsAppearInEveryListingProjection() throws IOException {
    var spec = readSpec();
    for (String name : new String[]{"ResourceSummary", "OpenResourceSummary", "FilesystemResourceRecord"}) {
      assertEnum(spec.at("/components/schemas/" + name + "/properties/resourceType"),
          "folder", "field", "element", "template", "instance", "value-constraint");
    }
    for (String suffix : new String[]{"", "/download"}) {
      assertTrue(spec.path("paths").path("/open/value-constraints/{id}" + suffix).has("get"));
    }
  }

  @Test
  void everySchemaArtifactDocumentsDraftVersionRenumbering() throws IOException {
    JsonNode spec = readSpec();
    JsonNode requestSchema = spec.at("/components/schemas/RenumberDraftRequest");
    assertFalse(requestSchema.isMissingNode(), "RenumberDraftRequest schema missing");
    assertFalse(requestSchema.path("additionalProperties").asBoolean(true), "RenumberDraftRequest must be closed");
    assertTrue(requestSchema.path("properties").has("newVersion"));

    for (String path : new String[]{"/templates/{id}/version", "/template-elements/{id}/version",
        "/template-fields/{id}/version", "/value-constraints/{id}/version"}) {
      JsonNode patch = spec.path("paths").path(path).path("patch");
      assertFalse(patch.isMissingNode(), "Missing PATCH on " + path);
      assertEquals("#/components/schemas/RenumberDraftRequest",
          patch.at("/requestBody/content/application~1json/schema/$ref").asText(), path);
      assertEquals("#/components/schemas/ArtifactRecord",
          patch.at("/responses/200/content/application~1json/schema/$ref").asText(), path);
      assertTrue(patch.at("/responses/200/headers").has("ETag"), path + " missing ETag response header");
      for (String code : new String[]{"400", "401", "403", "404", "409", "412", "415", "428", "500"}) {
        assertTrue(patch.path("responses").has(code), path + " missing response " + code);
      }
    }
  }
}
