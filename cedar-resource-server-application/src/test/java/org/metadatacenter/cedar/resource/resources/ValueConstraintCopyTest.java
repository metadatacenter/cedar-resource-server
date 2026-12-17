package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.metadatacenter.util.json.JsonMapper;

/** The document preparation and refusals the copy command adds for value constraints and bound schemas. */
class ValueConstraintCopyTest {

  private static final String COLLECTION = "https://repo.metadatacenter.orgx/value-constraints/";
  private static final String UUID = "10000000-0000-4000-8000-000000000001";

  @Test
  void aPublishedRevisionBecomesTheFirstDraftOfANewSeries() throws Exception {
    ObjectNode document = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree("""
        {"@id": null, "pav:version": "1.2.2", "bibo:status": "bibo:published",
         "pav:previousVersion": "https://repo.metadatacenter.orgx/value-constraints/prior",
         "_valueConstraints": {"datatype": "xsd:string", "minLength": 6}}""");

    ValueConstraintCopy.freshSeries(document);

    Assertions.assertEquals("0.0.1", document.path("pav:version").asText());
    Assertions.assertEquals("bibo:draft", document.path("bibo:status").asText());
    Assertions.assertFalse(document.has("pav:previousVersion"), document.toString());
    Assertions.assertEquals(6, document.path("_valueConstraints").path("minLength").asInt(),
        "the rules must be copied unchanged");
  }

  @Test
  void aCopyIdMustBeAValueConstraintIdentityWithAUuid() {
    Assertions.assertNull(ValueConstraintCopy.copyIdRefusal(COLLECTION, COLLECTION + UUID));
    for (String refused : new String[]{COLLECTION + "not-a-uuid", COLLECTION, COLLECTION + UUID + "/x",
        "https://repo.metadatacenter.orgx/template-fields/" + UUID}) {
      Response refusal = ValueConstraintCopy.copyIdRefusal(COLLECTION, refused);
      Assertions.assertNotNull(refusal, refused);
      Assertions.assertEquals(400, refusal.getStatus(), refused);
    }
    Assertions.assertFalse(ValueConstraintCopy.mintedIdentity(COLLECTION, null));
  }

  @Test
  void theInternalArtifactServerParametersAreNeverAcceptedFromACaller() {
    Assertions.assertNull(ValueConstraintCopy.callerParameterRefusal(null, "id"));
    MultivaluedHashMap<String, String> ordinary = new MultivaluedHashMap<>();
    ordinary.add("format", "json");
    Assertions.assertNull(ValueConstraintCopy.callerParameterRefusal(ordinary, "id"));
    for (String internal : new String[]{"resolve_bindings", "value_constraint_transition", "valueConstraintTransition", "resolveBindings", "exact_version"}) {
      MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
      query.add(internal, "true");
      Response refusal = ValueConstraintCopy.callerParameterRefusal(query, "id");
      Assertions.assertNotNull(refusal, internal);
      Assertions.assertEquals(400, refusal.getStatus(), internal);
    }
  }

  @Test
  void aReferenceOperandIsFoundWhereverTheRulesHoldIt() throws Exception {
    JsonNode flat = JsonMapper.STRICT_MAPPER.readTree("""
        {"_valueConstraints": {"datatype": "iri", "values": [{"type": "branch", "sourceAcronym": "CL"}]}}""");
    JsonNode intersection = JsonMapper.STRICT_MAPPER.readTree("""
        {"_valueConstraints": {"datatype": "iri", "values": [{"type": "intersection", "of": [
          {"type": "branch"}, {"type": "reference", "id": "x", "version": "2.0.0"}]}]}}""");
    JsonNode exclusion = JsonMapper.STRICT_MAPPER.readTree("""
        {"_valueConstraints": {"datatype": "iri", "values": [{"type": "class"}],
         "exclude": [{"type": "reference", "id": "x", "version": "1.1.0"}]}}""");
    JsonNode outsideTheRules = JsonMapper.STRICT_MAPPER.readTree("""
        {"type": "reference", "_valueConstraints": {"datatype": "xsd:string"}}""");

    Assertions.assertFalse(ValueConstraintCopy.hasReferenceOperand(flat));
    Assertions.assertTrue(ValueConstraintCopy.hasReferenceOperand(intersection));
    Assertions.assertTrue(ValueConstraintCopy.hasReferenceOperand(exclusion));
    Assertions.assertFalse(ValueConstraintCopy.hasReferenceOperand(outsideTheRules));

    Response refusal = ValueConstraintCopy.referenceOperandRefusal("id");
    Assertions.assertEquals(403, refusal.getStatus());
  }

  @Test
  void theBindingParameterIsAppendedToTheResourceServersOwnUrl() {
    Assertions.assertEquals("http://artifact/template-fields?resolve_bindings=true",
        ValueConstraintCopy.withResolvedBindings("http://artifact/template-fields"));
    Assertions.assertEquals("http://artifact/template-fields/x?a=b&resolve_bindings=true",
        ValueConstraintCopy.withResolvedBindings("http://artifact/template-fields/x?a=b"));
    Assertions.assertThrows(IllegalArgumentException.class,
        () -> ValueConstraintCopy.withResolvedBindings("http://artifact/x#fragment"));
  }
}
