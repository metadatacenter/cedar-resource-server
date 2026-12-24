package org.metadatacenter.cedar.resource.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;

import javax.net.ssl.SSLSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Hermetic tests for request construction, response parsing, and fail-safe resolution. */
class TerminologyVersionResolverTest {

  @Test void missingPinsFailInInlineAndBoundRulesWithoutRewritingTheCache() throws Exception {
    var resolver = resolver("https://terms.example", null, new AtomicReference<>(), 200,
        "[{\"versionId\":\"retained\"}]");
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    for (String json : List.of(
        """
        {"_valueConstraints":{"ontologies":[{"acronym":"GAZ","version":{"id":"gone"}}]}}
        """,
        """
        {"_valueConstraintRef":{"version":"1.0.0"},"_valueConstraints":{"values":[{"type":"reference",
          "resolved":{"exclude":[{"type":"intersection","of":[{"type":"branch","sourceAcronym":"GAZ",
          "version":{"id":"gone"}}]}]}}]}}
        """)) {
      var document = mapper.readTree(json);
      org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
          () -> org.metadatacenter.artifacts.util.TemplateVersionFreezer.freeze(document, resolver));
      assertEquals(mapper.readTree(json), document);
      var retained = mapper.readTree(json.replace("gone", "retained"));
      var copy = retained.deepCopy();
      org.metadatacenter.artifacts.util.TemplateVersionFreezer.freeze(retained, resolver);
      assertEquals(copy, retained);
    }
  }

  @Test void onlyExactPositiveEvidenceConfirmsCurrentDistribution() {
    String body = """
        {"mode":"unversioned","sourceSystem":"bioportal-current","sourceAcronym":"GAZ"}
        """;
    var resolver = resolver("https://terms.example", null, new AtomicReference<>(), 200, body);
    assertTrue(resolver.servesUnversioned("bioportal", "GAZ"));
    assertTrue(resolver.servesUnversioned("bioportal-current", "GAZ"));
    org.junit.jupiter.api.Assertions.assertFalse(resolver.servesUnversioned("other", "GAZ"));
    org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
        () -> resolver.servesUnversioned("bioportal", "HHEARVS"));
    var offline = resolver("https://terms.example", null, new AtomicReference<>(), 503, body);
    org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
        () -> offline.servesUnversioned("bioportal", "GAZ"));
  }

  @Test
  void historicalPinsUseContentIdentityWithinTheRequestedOntology() {
    AtomicReference<HttpRequest> seen = new AtomicReference<>();
    var resolver = resolver("https://terms.example/api", "Bearer user", seen, 200,
        """
        [{"versionId":"new","version":"display","latest":true},{"versionId":"previous","latest":false}]
        """);
    assertTrue(resolver.hasRelease("MY ONT", "previous"));
    assertEquals("https://terms.example/api/bioportal/ontologies/MY%20ONT/versions?version_id=previous", seen.get().uri().toString());
    assertEquals(Optional.of("Bearer user"), seen.get().headers().firstValue("Authorization"));
    seen.set(null);
    assertTrue(resolver.hasRelease("MY ONT", "previous"));
    org.junit.jupiter.api.Assertions.assertNull(seen.get());
    org.junit.jupiter.api.Assertions.assertFalse(resolver.hasRelease("MY ONT", "display"));
    assertEquals("version_id=display", seen.get().uri().getQuery());
    seen.set(null);
    org.junit.jupiter.api.Assertions.assertFalse(resolver.hasRelease("MY ONT", "latest"));
    org.junit.jupiter.api.Assertions.assertFalse(resolver.hasRelease("MY ONT", "LATEST"));
    org.junit.jupiter.api.Assertions.assertFalse(resolver.hasRelease("MY ONT", " previous "));
    org.junit.jupiter.api.Assertions.assertNull(seen.get());
  }

  @Test
  void missingReleaseEvidenceIsAnOutageAndNeverAMatch() {
    for (String body : List.of("[]", "{}", "null", "[{}]", "invalid")) {
      var lookup = resolver("https://terms.example", null, new AtomicReference<>(), 200, body);
      org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> lookup.hasRelease("CL", "id"));
    }
  }


  @Test
  void acronymLookupEncodesThePathPropagatesAuthorizationAndParsesTheFullTriple() {
    AtomicReference<HttpRequest> seen = new AtomicReference<>();
    TerminologyVersionResolver resolver = resolver("https://terms.example/api/", "Bearer abc", seen,
        200, "{\"id\":\"hash-1\",\"effectiveDate\":\"2026-07-01\",\"declaredVersion\":\"v3\"}");

    Optional<VersionSpec> result = resolver.currentVersionByAcronym("MY ONT/1");

    assertEquals("https://terms.example/api/versions/current?source_acronym=MY+ONT%2F1",
        seen.get().uri().toString());
    assertEquals(Optional.of("Bearer abc"), seen.get().headers().firstValue("Authorization"));
    assertEquals(Optional.of(new VersionSpec("hash-1", Optional.of("2026-07-01"), Optional.of("v3"))), result);
  }

  @Test
  void sourceExplicitLookupsPropagateNonDefaultSourceSystem() {
    AtomicReference<HttpRequest> seen = new AtomicReference<>();
    TerminologyVersionResolver resolver = resolver("https://terms.example/api/", null, seen,
        200, "{\"id\":\"hash-agro\"}");

    Optional<VersionSpec> result = resolver.currentVersionByAcronym("agroportal", "AGROVOC");
    assertEquals("https://terms.example/api/versions/current?source_acronym=AGROVOC&source_system=agroportal",
        seen.get().uri().toString());
    assertEquals(Optional.of(new VersionSpec("hash-agro", Optional.empty(), Optional.empty())), result);

    resolver.currentVersionByAcronym("bioportal", "DOID");
    assertEquals("https://terms.example/api/versions/current?source_acronym=DOID",
        seen.get().uri().toString());

    TerminologyVersionResolver pinResolver = resolver("https://terms.example/api", null, seen, 200,
        "[{\"versionId\":\"v-agro\",\"latest\":true}]");
    assertTrue(pinResolver.hasRelease("agroportal", "AGROVOC", "v-agro"));
    assertEquals("https://terms.example/api/bioportal/ontologies/AGROVOC/versions?version_id=v-agro&source_system=agroportal",
        seen.get().uri().toString());
  }

  @Test
  void classLookupNamesTheSourceAndTheExactClassInOneRequest() {
    AtomicReference<HttpRequest> seen = new AtomicReference<>();
    TerminologyVersionResolver resolver = resolver("https://terms.example", null, seen, 200, "{\"id\":\"h\"}");
    URI term = URI.create("http://example.org/C-1?x=y&z=a");
    String pair = "https://terms.example/versions/current?source_acronym=MY+ONT"
        + "&term_iri=http%3A%2F%2Fexample.org%2FC-1%3Fx%3Dy%26z%3Da";

    assertEquals(Optional.of(new VersionSpec("h", Optional.empty(), Optional.empty())),
        resolver.currentVersionByClass("BioPortal", "MY ONT", term));
    assertEquals(pair, seen.get().uri().toString());
    assertTrue(seen.get().headers().firstValue("Authorization").isEmpty());
    resolver.currentVersionByClass(" AgroPortal ", "MY ONT", term);
    assertEquals(pair + "&source_system=agroportal", seen.get().uri().toString());
  }

  /** 400 is how a server without the paired lookup answers. No answer sends a second, looser request. */
  @ParameterizedTest
  @ValueSource(ints = {400, 404, 500, 503})
  void anUnresolvedClassIsCountedAndNeverLookedUpAnotherWay(int status) {
    List<String> requests = new java.util.ArrayList<>();
    var resolver = new TerminologyVersionResolver("https://terms.example", null, request -> {
      requests.add(request.uri().getQuery());
      return new StubResponse(request, status, "{\"id\":\"efo-release\"}");
    });

    assertTrue(resolver.currentVersionByClass("bioportal", "CCONT",
        URI.create("http://www.ebi.ac.uk/efo/EFO_0001794")).isEmpty());
    assertEquals(List.of("source_acronym=CCONT&term_iri=http://www.ebi.ac.uk/efo/EFO_0001794"), requests);
    assertEquals(1, resolver.getSkippedResolutionCount());
  }

  @Test
  void anUnversionedAnswerCannotPinAClass() {
    var resolver = resolver("https://terms.example", null, new AtomicReference<>(), 200,
        "{\"mode\":\"unversioned\",\"sourceSystem\":\"bioportal-current\",\"sourceAcronym\":\"GAZ\"}");
    assertTrue(resolver.currentVersionByClass("bioportal", "GAZ", URI.create("http://example.org/place")).isEmpty());
    assertEquals(1, resolver.getSkippedResolutionCount());
  }

  @Test
  void aConfirmedUnversionedSourceStillAdmitsAnExplicitClassWithoutAPin() throws Exception {
    var resolver = resolver("https://terms.example", null, new AtomicReference<>(), 200,
        "{\"mode\":\"unversioned\",\"sourceSystem\":\"bioportal-current\",\"sourceAcronym\":\"GAZ\"}");
    var field = new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
        {"_valueConstraints":{"classes":[{"source":"GAZ","uri":"http://purl.obolibrary.org/obo/GAZ_00000448"}]}}
        """);
    org.metadatacenter.artifacts.util.TemplateVersionFreezer.freeze(field, resolver);
    assertEquals("bioportal-current", field.at("/_valueConstraints/classes/0/sourceSystem").asText());
    assertTrue(field.at("/_valueConstraints/classes/0/version").isMissingNode());
    assertEquals(0, resolver.getSkippedResolutionCount());
  }

  @Test
  void valueSetLookupNormalizesABaseWithoutATrailingSlashAndEncodesTheCollection() {
    AtomicReference<HttpRequest> seen = new AtomicReference<>();
    TerminologyVersionResolver resolver = resolver("https://terms.example/root", null, seen, 200, "{\"id\":\"h\"}");

    resolver.currentVersionByValueSetCollection("collection/a b");

    assertEquals("https://terms.example/root/versions/current?collection=collection%2Fa+b",
        seen.get().uri().toString());
  }

  @ParameterizedTest
  @ValueSource(ints = {404, 500})
  void anyNonSuccessfulStatusIsAnUnresolvedVersion(int status) {
    TerminologyVersionResolver resolver = resolver("https://terms.example", null,
        new AtomicReference<>(), status, "{\"id\":\"ignored\"}");

    assertTrue(resolver.currentVersionByAcronym("DOID").isEmpty());
    assertEquals(1, resolver.getSkippedResolutionCount());
  }

  @Test
  void malformedJsonIsAnUnresolvedVersion() {
    TerminologyVersionResolver resolver = resolver("https://terms.example", null,
        new AtomicReference<>(), 200, "not-json");

    assertTrue(resolver.currentVersionByAcronym("DOID").isEmpty());
    assertEquals(1, resolver.getSkippedResolutionCount());
  }

  @Test
  void aResponseWithoutAnIdIsAnUnresolvedVersion() {
    TerminologyVersionResolver resolver = resolver("https://terms.example", null,
        new AtomicReference<>(), 200, "{\"effectiveDate\":\"2026-07-01\"}");

    assertTrue(resolver.currentVersionByAcronym("DOID").isEmpty());
    assertEquals(1, resolver.getSkippedResolutionCount());
  }

  @Test
  void aNonTextualIdIsAnUnresolvedVersion() {
    TerminologyVersionResolver resolver = resolver("https://terms.example", null,
        new AtomicReference<>(), 200, "{\"id\":42}");

    assertTrue(resolver.currentVersionByAcronym("DOID").isEmpty());
    assertEquals(1, resolver.getSkippedResolutionCount());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   "})
  void anEmptyOrBlankIdIsAnUnresolvedVersion(String id) {
    TerminologyVersionResolver resolver = resolver("https://terms.example", null,
        new AtomicReference<>(), 200, "{\"id\":\"" + id + "\",\"effectiveDate\":\"2026-07-01\"}");

    assertTrue(resolver.currentVersionByAcronym("DOID").isEmpty());
    assertEquals(1, resolver.getSkippedResolutionCount());
  }

  @Test
  void nonTextualOptionalFieldsAreIgnoredWithoutDiscardingAValidId() {
    TerminologyVersionResolver resolver = resolver("https://terms.example", null,
        new AtomicReference<>(), 200, "{\"id\":\"h\",\"effectiveDate\":42,\"declaredVersion\":false}");

    assertEquals(Optional.of(new VersionSpec("h", Optional.empty(), Optional.empty())),
        resolver.currentVersionByAcronym("DOID"));
    assertEquals(0, resolver.getSkippedResolutionCount());
  }

  @Test
  void senderFailuresAreFailSafeAndReturnUnresolved() {
    TerminologyVersionResolver resolver = new TerminologyVersionResolver(
        "https://terms.example", null, request -> { throw new IllegalStateException("network down"); });

    assertTrue(resolver.currentVersionByAcronym("DOID").isEmpty());
    assertEquals(1, resolver.getSkippedResolutionCount());
  }

  private TerminologyVersionResolver resolver(String base, String authorization,
                                               AtomicReference<HttpRequest> seen,
                                               int status, String body) {
    return new TerminologyVersionResolver(base, authorization, request -> {
      seen.set(request);
      return new StubResponse(request, status, body);
    });
  }

  private record StubResponse(HttpRequest request, int statusCode, String body) implements HttpResponse<String> {
    @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
    @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
    @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
    @Override public URI uri() { return request.uri(); }
    @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
  }
}
