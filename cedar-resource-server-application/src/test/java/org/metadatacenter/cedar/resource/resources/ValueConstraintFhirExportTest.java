package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.metadatacenter.artifacts.model.core.Status;
import org.metadatacenter.artifacts.model.core.Version;
import org.metadatacenter.artifacts.model.core.fields.constraints.BranchOperator;
import org.metadatacenter.artifacts.model.core.fields.constraints.BranchValueConstraint;
import org.metadatacenter.artifacts.model.core.fields.constraints.ClassValueConstraint;
import org.metadatacenter.artifacts.model.core.fields.constraints.ValueType;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;
import org.metadatacenter.artifacts.model.renderer.JsonValueConstraintRenderer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintRules;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintRules.CodedOperand;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintRules.CodedRules;
import org.metadatacenter.artifacts.model.valueconstraint.fhir.FhirVersion;
import org.metadatacenter.artifacts.model.valueconstraint.fhir.FixtureFhirCodeSystemResolver;
import org.metadatacenter.util.json.JsonMapper;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ValueConstraintFhirExportTest {

  private static Path fixturesPath() {
    Path p = Path.of("..", "..", "cedar-test-artifacts", "contracts", "fhir", "exchange", "resolver-fixtures.json")
        .toAbsolutePath().normalize();
    if (Files.isRegularFile(p)) return p;
    return Path.of(System.getProperty("user.home"), "CEDAR", "cedar-test-artifacts",
        "contracts", "fhir", "exchange", "resolver-fixtures.json");
  }

  @Test
  void queryParamParsing() {
    MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
    assertTrue(ValueConstraintFhirExport.requestedFhirFormat(params).isEmpty());
    assertEquals(Boolean.TRUE, ValueConstraintFhirExport.parsePinExtensions(params));

    params.putSingle("format", "fhir-r4");
    assertEquals(Optional.of(FhirVersion.R4), ValueConstraintFhirExport.requestedFhirFormat(params));

    params.putSingle("format", "fhir-r5");
    assertEquals(Optional.of(FhirVersion.R5), ValueConstraintFhirExport.requestedFhirFormat(params));

    params.putSingle("format", "yaml");
    assertTrue(ValueConstraintFhirExport.requestedFhirFormat(params).isEmpty());

    params.putSingle("pin_extensions", "false");
    assertEquals(Boolean.FALSE, ValueConstraintFhirExport.parsePinExtensions(params));

    params.putSingle("pin_extensions", "maybe");
    assertNull(ValueConstraintFhirExport.parsePinExtensions(params));
  }

  @Test
  void exportsCodedAndRefusesNonCodedAndR4DescendantLeaf() throws Exception {
    Path fixtures = fixturesPath();
    Assumptions.assumeTrue(Files.isRegularFile(fixtures), "Fixtures missing at " + fixtures);
    FixtureFhirCodeSystemResolver resolver = FixtureFhirCodeSystemResolver.load(fixtures);
    JsonValueConstraintRenderer renderer = new JsonValueConstraintRenderer();

    // 1. Exact NCIt coded constraint -> 200 application/fhir+json with exact header
    ValueConstraintArtifact ncit = ValueConstraintArtifact.builder()
        .withName("NCIt Melanoma")
        .withIdentifier("https://example.org/fhir/ValueSet/ncit-melanoma")
        .withVersion(Version.fromString("1.0.0"))
        .withStatus(Status.PUBLISHED)
        .withRules(new CodedRules(List.of(new CodedOperand.ClassOperand(new ClassValueConstraint(
            URI.create("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl#C3224"),
            "NCIT", "Melanoma", "Melanoma", ValueType.ONTOLOGY_CLASS,
            Optional.of(URI.create("http://ncicb.nci.nih.gov/xml/owl/EVS/Thesaurus.owl")),
            Optional.of("bioportal"),
            Optional.of(new VersionSpec(
                "aa00000000000000000000000000000000000000000000000000000000000001",
                Optional.of("2026-11-30"), Optional.of("26.11e"))))))))
        .build();
    ObjectNode ncitJson = renderer.renderValueConstraintArtifact(ncit);
    Response ok = ValueConstraintFhirExport.exportWithResolver(resolver, resolver, ncitJson, "vc-1", FhirVersion.R4, true);
    assertEquals(200, ok.getStatus());
    assertEquals("exact", ok.getHeaderString(ValueConstraintFhirExport.HEADER_FIDELITY));
    assertEquals("false", ok.getHeaderString(ValueConstraintFhirExport.HEADER_PIN_PRECISION_LOSS));
    assertEquals("attachment; filename=\"vc-1-fhir-r4.json\"", ok.getHeaderString("Content-Disposition"));
    JsonNode vsNode = JsonMapper.STRICT_MAPPER.readTree((byte[]) ok.getEntity());
    assertEquals("ValueSet", vsNode.path("resourceType").asText());
    assertEquals("https://example.org/fhir/ValueSet/ncit-melanoma", vsNode.path("url").asText());

    // 2. Reused version ICD10CM strict plain export -> 200 with lossy header + pin precision loss = true
    ValueConstraintArtifact icd = ValueConstraintArtifact.builder()
        .withName("ICD10CM 2026 Older")
        .withVersion(Version.fromString("1.0.0"))
        .withStatus(Status.PUBLISHED)
        .withRules(new CodedRules(List.of(new CodedOperand.ClassOperand(new ClassValueConstraint(
            URI.create("http://purl.bioontology.org/ontology/ICD10CM/E11.9"),
            "ICD10CM", "Type 2 diabetes", "Type 2 diabetes", ValueType.ONTOLOGY_CLASS,
            Optional.of(URI.create("http://purl.bioontology.org/ontology/ICD10CM")),
            Optional.of("bioportal"),
            Optional.of(new VersionSpec(
                "bb00000000000000000000000000000000000000000000000000000000000001",
                Optional.of("2025-10-01"), Optional.of("2026"))))))))
        .build();
    Response icdPlain = ValueConstraintFhirExport.exportWithResolver(
        resolver, resolver, renderer.renderValueConstraintArtifact(icd), "vc-2", FhirVersion.R4, false);
    assertEquals(200, icdPlain.getStatus());
    assertEquals("lossy", icdPlain.getHeaderString(ValueConstraintFhirExport.HEADER_FIDELITY));
    assertEquals("true", icdPlain.getHeaderString(ValueConstraintFhirExport.HEADER_PIN_PRECISION_LOSS));

    // 3. R5 descendant-leaf -> 406 for R4, 200 for R5
    ValueConstraintArtifact leaf = ValueConstraintArtifact.builder()
        .withName("Leaf Only")
        .withRules(new CodedRules(List.of(new CodedOperand.BranchOperand(new BranchValueConstraint(
            URI.create("http://purl.bioontology.org/ontology/SNOMEDCT/404684003"),
            "SNOMEDCT", "SNOMEDCT", "Clinical finding", 0,
            Optional.of(URI.create("http://purl.bioontology.org/ontology/SNOMEDCT")),
            Optional.of("bioportal"), Optional.empty(), Optional.empty(),
            Optional.of(BranchOperator.DESCENDANT_LEAF))))))
        .build();
    ObjectNode leafJson = renderer.renderValueConstraintArtifact(leaf);
    assertEquals(406, ValueConstraintFhirExport.exportWithResolver(
        resolver, resolver, leafJson, "vc-3", FhirVersion.R4, true).getStatus());
    Response leafR5 = ValueConstraintFhirExport.exportWithResolver(
        resolver, resolver, leafJson, "vc-3", FhirVersion.R5, true);
    assertEquals(200, leafR5.getStatus());
    assertEquals("attachment; filename=\"vc-3-fhir-r5.json\"", leafR5.getHeaderString("Content-Disposition"));

    // 4. Non-coded xsd:string -> 406 Not Acceptable
    ValueConstraintArtifact text = ValueConstraintArtifact.builder()
        .withName("Short Text")
        .withRules(new ValueConstraintRules.StringRules(Optional.of(1), Optional.of(10), Optional.empty()))
        .build();
    assertEquals(406, ValueConstraintFhirExport.exportWithResolver(
        resolver, resolver, renderer.renderValueConstraintArtifact(text), "vc-4", FhirVersion.R4, true).getStatus());
  }
}
