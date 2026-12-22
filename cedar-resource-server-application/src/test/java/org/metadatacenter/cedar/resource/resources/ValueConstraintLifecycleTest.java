package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;
import org.metadatacenter.artifacts.util.ControlledTermVersionFreezer;
import org.metadatacenter.cedar.resource.artifact.ArtifactServerUtil;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerValueConstraintCurrentUserReport;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.util.json.JsonMapper;

import java.net.URI;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The value-constraint lifecycle checks, without a server: pin verification fails closed, freeze failures
 * separate retryable outages from invalid pins, a caller can not send the internal transition parameter,
 * routes and types must agree, definition writes gate both transitions, and a successor needs an exact
 * published predecessor on which both stores agree.
 */
class ValueConstraintLifecycleTest {

  private static final String ID = "https://repo.metadatacenter.orgx/value-constraints/10000000-0000-4000-8000-000000000001";

  // Pin verification

  @Test
  void withoutATrustedCheckEveryExistingPinIsRefusedAsUnverified() {
    ValueConstraintLifecycle.PinVerification pins = ValueConstraintLifecycle.PinVerification.unavailable();
    assertFalse(pins.test("OBI", "2024-01-01"));
    assertFalse(pins.test("NCIT", "24.01d"));
    assertEquals(2, pins.unverifiedCount());
    assertEquals(0, pins.refusedCount());
  }

  @Test
  void aTrustedCheckAcceptsOnlyWhatItConfirms() {
    ValueConstraintLifecycle.PinVerification pins =
        ValueConstraintLifecycle.PinVerification.backedBy((acronym, version) -> "OBI".equals(acronym) && "1".equals(version));
    assertTrue(pins.test("OBI", "1"));
    assertFalse(pins.test("OBI", "2"));
    assertEquals(1, pins.refusedCount());
    assertEquals(0, pins.unverifiedCount());
  }

  @Test
  void aFailingTrustedCheckCountsAsUnavailableAndRefuses() {
    ValueConstraintLifecycle.PinVerification pins = ValueConstraintLifecycle.PinVerification.backedBy((a, v) -> {
      throw new IllegalStateException("terminology server unreachable");
    });
    assertFalse(pins.test("OBI", "1"));
    assertEquals(1, pins.unverifiedCount());
  }

  @Test
  void aMalformedPinIsRefusedWithoutConsultingTheCheck() {
    AtomicInteger calls = new AtomicInteger();
    ValueConstraintLifecycle.PinVerification pins = ValueConstraintLifecycle.PinVerification.backedBy((a, v) -> {
      calls.incrementAndGet();
      return true;
    });
    assertFalse(pins.test(null, "1"));
    assertFalse(pins.test("OBI", " "));
    assertEquals(0, calls.get());
    assertEquals(2, pins.refusedCount());
  }

  @Test
  void aBackedVerificationNeedsACheck() {
    assertThrows(IllegalArgumentException.class, () -> ValueConstraintLifecycle.PinVerification.backedBy(null));
  }

  // Freeze refusals

  @Test
  void anUnresolvedReleaseIsARetryableDependencyFailure() {
    Response refusal = ValueConstraintLifecycle.freezeRefusal(ID, 1,
        ValueConstraintLifecycle.PinVerification.unavailable(), "unresolved");
    assertEquals(503, refusal.getStatus());
    assertEquals(CedarErrorKey.PINNED_VERSION_UNAVAILABLE.getValue(), errorKey(refusal));
  }

  @Test
  void anUnverifiablePinIsARetryableDependencyFailure() {
    ValueConstraintLifecycle.PinVerification pins = ValueConstraintLifecycle.PinVerification.unavailable();
    pins.test("OBI", "1");
    assertEquals(503, ValueConstraintLifecycle.freezeRefusal(ID, 0, pins, "unverified").getStatus());
  }

  @Test
  void aPinTheCheckRefusedIsTheCallersToCorrect() {
    ValueConstraintLifecycle.PinVerification pins = ValueConstraintLifecycle.PinVerification.backedBy((a, v) -> false);
    pins.test("OBI", "missing");
    Response refusal = ValueConstraintLifecycle.freezeRefusal(ID, 0, pins, "refused");
    assertEquals(400, refusal.getStatus());
    assertEquals(CedarErrorKey.PINNED_VERSION_UNAVAILABLE.getValue(), errorKey(refusal));
  }

  @Test
  void anOverreachingFreezeIsAServerErrorThatWritesNothing() {
    assertEquals(500, ValueConstraintLifecycle.unfrozenPublicationRefusal(ID).getStatus());
    assertEquals(500, ValueConstraintLifecycle.unconditionalPublicationRefusal(ID).getStatus());
  }

  // Strict freeze of a rule with no terminology dependency

  @Test
  void aTextRulePublishesWithOnlyItsLifecycleChangedAndTheDraftUntouched() throws Exception {
    ObjectNode draft = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree("""
        {"@id": "%s", "@type": "https://schema.metadatacenter.org/core/ValueConstraint",
         "schema:name": "Specimen identifier", "schema:schemaVersion": "1.7.0",
         "pav:version": "0.0.1", "bibo:status": "bibo:draft",
         "_valueConstraints": {"datatype": "xsd:string", "minLength": 6, "maxLength": 16, "regex": "^SP-[A-Z0-9]+$"}}
        """.formatted(ID));
    ObjectNode before = draft.deepCopy();
    AtomicInteger lookups = new AtomicInteger();
    ObjectNode published = ValueConstraintLifecycle.publicationCandidate(draft, ResourceVersion.forValue("1.2.2"),
        countingResolver(lookups), ValueConstraintLifecycle.PinVerification.unavailable(), candidate -> { });

    assertEquals(before, draft, "the stored draft must not be modified");
    assertEquals("1.2.2", published.path("pav:version").asText());
    assertEquals("bibo:published", published.path("bibo:status").asText());
    assertEquals(before.get("_valueConstraints"), published.get("_valueConstraints"));
    assertEquals(0, lookups.get(), "a text rule needs no terminology lookup");
  }

  @Test
  void aLegacyPinVerifierMustStillVerifyThePinBeforePublication() throws Exception {
    ObjectNode draft = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree("""
        {"@id":"%s","bibo:status":"bibo:draft","pav:version":"0.0.1",
         "_valueConstraints":{"datatype":"iri","values":[{"type":"ontology","sourceAcronym":"CL",
           "sourceName":"Cell Ontology","sourceSystem":"bioportal","version":{"id":"%s"}}]}}
        """.formatted(ID, "a".repeat(64)));
    AtomicInteger pins = new AtomicInteger();
    assertThrows(IllegalStateException.class, () -> ValueConstraintLifecycle.publicationCandidate(draft,
        ResourceVersion.forValue("1.2.2"), countingResolver(new AtomicInteger()), (source, version) -> {
          assertEquals("CL", source);
          assertEquals("a".repeat(64), version);
          pins.incrementAndGet();
          return false;
        }, candidate -> { throw new AssertionError("an unverified pin reached the dependency check"); }));
    assertEquals(1, pins.get());
    assertEquals("bibo:draft", draft.path("bibo:status").asText());
  }

  // The internal transition parameter

  @Test
  void aCallerCanNotSendTheTransitionParameter() {
    MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
    query.add(ArtifactServerUtil.VALUE_CONSTRAINT_TRANSITION, "publish");
    Response refusal = ValueConstraintLifecycle.callerTransitionRefusal(query, ID);
    assertNotNull(refusal);
    assertEquals(400, refusal.getStatus());
    assertEquals(CedarErrorKey.INVALID_INPUT.getValue(), errorKey(refusal));

    MultivaluedHashMap<String, String> empty = new MultivaluedHashMap<>();
    empty.add(ArtifactServerUtil.VALUE_CONSTRAINT_TRANSITION, null);
    assertNotNull(ValueConstraintLifecycle.callerTransitionRefusal(empty, ID), "a bare parameter is refused too");
  }

  @Test
  void otherQueryParametersAreLeftToTheCommand() {
    MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
    query.add("folder_id", "x");
    assertNull(ValueConstraintLifecycle.callerTransitionRefusal(query, ID));
    assertNull(ValueConstraintLifecycle.callerTransitionRefusal(null, ID));
  }

  // Routes, types and the deployment switch

  @Test
  void aValueConstraintIsPublishedOnlyThroughItsOwnRoute() {
    assertNull(ValueConstraintLifecycle.routeRefusal(true, CedarResourceType.VALUE_CONSTRAINT, ID));
    assertEquals(400, ValueConstraintLifecycle.routeRefusal(false, CedarResourceType.VALUE_CONSTRAINT, ID).getStatus());
    assertEquals(400, ValueConstraintLifecycle.routeRefusal(true, CedarResourceType.FIELD, ID).getStatus());
    assertNull(ValueConstraintLifecycle.routeRefusal(false, CedarResourceType.TEMPLATE, ID),
        "other types keep the existing behaviour");
  }

  @Test
  void definitionWritesGateBothTransitions() {
    Response refused = ValueConstraintLifecycle.writesDisabledRefusal(false, CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
    assertNotNull(refused);
    assertEquals(403, refused.getStatus());
    assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED.getValue(), errorKey(refused));
    assertNull(ValueConstraintLifecycle.writesDisabledRefusal(true, CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED));
  }

  // Successor predecessors

  @Test
  void aSuccessorOfAnExactPublishedRevisionIsAccepted() throws Exception {
    assertNull(ValueConstraintLifecycle.successorRefusal(report("bibo:published", "1.2.2"),
        document(ID, "bibo:published", "1.2.2"), ID));
  }

  @Test
  void aSuccessorIsRefusedUnlessBothStoresAgreeOnAnExactPublishedRevision() throws Exception {
    String other = ID.replace("0001", "0009");
    for (Response refusal : new Response[]{
        ValueConstraintLifecycle.successorRefusal(report("bibo:draft", "1.2.2"), document(ID, "bibo:published", "1.2.2"), ID),
        ValueConstraintLifecycle.successorRefusal(report("bibo:published", "1.2.2"), document(ID, "bibo:draft", "1.2.2"), ID),
        ValueConstraintLifecycle.successorRefusal(report("bibo:published", "1.2.1"), document(ID, "bibo:published", "1.2.2"), ID),
        ValueConstraintLifecycle.successorRefusal(report("bibo:published", "1.2.2"), document(other, "bibo:published", "1.2.2"), ID)}) {
      assertNotNull(refusal);
      assertEquals(400, refusal.getStatus());
      assertEquals(CedarErrorKey.CREATE_DRAFT_ONLY_FROM_PUBLISHED.getValue(), errorKey(refusal));
    }
  }

  @Test
  void aGraphFailureAfterPublicationNamesTheRepair() {
    String message = ValueConstraintLifecycle.graphRepairNeeded(ID, "\"7\"");
    assertTrue(message.contains(ID) && message.contains("needs repair") && message.contains("\"7\""), message);
  }

  // Fixtures

  private static FolderServerValueConstraintCurrentUserReport report(String status, String version) {
    FolderServerValueConstraintCurrentUserReport report = new FolderServerValueConstraintCurrentUserReport();
    report.setPublicationStatus(status);
    report.setVersion(version);
    return report;
  }

  private static ObjectNode document(String id, String status, String version) {
    return JsonMapper.STRICT_MAPPER.createObjectNode().put("@id", id).put("bibo:status", status)
        .put("pav:version", version);
  }

  private static String errorKey(Response response) {
    return ((CedarError) response.getEntity()).errorKey;
  }

  private static ControlledTermVersionFreezer.VersionResolver countingResolver(AtomicInteger lookups) {
    return new ControlledTermVersionFreezer.VersionResolver() {
      @Override
      public Optional<VersionSpec> currentVersionByAcronym(String acronym) {
        lookups.incrementAndGet();
        return Optional.empty();
      }

      @Override
      public Optional<VersionSpec> currentVersionByClassUri(URI classUri) {
        lookups.incrementAndGet();
        return Optional.empty();
      }

      @Override
      public Optional<VersionSpec> currentVersionByValueSetCollection(String vsCollection) {
        lookups.incrementAndGet();
        return Optional.empty();
      }
    };
  }
}
