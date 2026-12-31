package org.metadatacenter.cedar.resource.resources;

import org.metadatacenter.rest.exception.CedarAssertionException;

import org.junit.jupiter.api.Test;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.server.jsonld.UnresolvableIdentifierException;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.server.search.elasticsearch.worker.BooleanAnswerFilter;
import org.metadatacenter.server.search.elasticsearch.worker.CategoryMatch;
import org.metadatacenter.server.search.elasticsearch.worker.SearchQueryField;
import org.metadatacenter.server.search.elasticsearch.worker.ValueCountFilter;
import org.metadatacenter.server.search.elasticsearch.worker.VersionRangeFilter;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit coverage for search parameter parsing and validation helpers in {@link AbstractSearchResource}.
 */
class SearchDatatypeFilterTest {

  private static final String USER_BASE = "https://metadatacenter.org/users/";
  private static final String CURRENT_USER = USER_BASE + "11111111-1111-4111-8111-111111111111";
  private static final String TEMPLATE_ID = "https://repo.metadatacenter.org/templates/22222222-2222-4222-8222-222222222222";

  @Test
  void oneOrSeveralDatatypesAreReadInOrderWithoutRepeats() throws CedarException {
    assertEquals(List.of(), AbstractSearchResource.datatypes(null));
    assertEquals(List.of(), AbstractSearchResource.datatypes(List.of()));
    assertEquals(List.of("xsd:string"), AbstractSearchResource.datatypes(List.of("xsd:string")));
    assertEquals(List.of("iri", "xsd:decimal", "xsd:dateTime"),
        AbstractSearchResource.datatypes(List.of("iri, xsd:decimal", "iri,xsd:dateTime")));
  }

  @Test
  void aBlankOrMalformedDatatypeIsRefused() {
    for (String malformed : List.of("", " ", "xsd:", ":string", "string", "iri,", ",iri", "xsd:string;x",
        "xsd:a b", "IRI")) {
      assertThrows(CedarException.class, () -> AbstractSearchResource.datatypes(List.of(malformed)), malformed);
    }
    List<String> many = new ArrayList<>();
    for (int i = 0; i < 21; i++) {
      many.add("ex:type" + i);
    }
    assertThrows(CedarException.class, () -> AbstractSearchResource.datatypes(List.of(String.join(",", many))));
  }

  @Test
  void valueCountFilterParsesExactAndBoundedCountsAndRejectsInvalidCombinations() throws CedarException {
    assertTrue(AbstractSearchResource.valueCountFilter(Optional.empty(), Optional.empty(), Optional.empty()).isEmpty());
    assertEquals(Optional.of(ValueCountFilter.exact(2)),
        AbstractSearchResource.valueCountFilter(Optional.of(2), Optional.empty(), Optional.empty()));
    assertEquals(Optional.of(new ValueCountFilter(2, 10)),
        AbstractSearchResource.valueCountFilter(Optional.empty(), Optional.of(2), Optional.of(10)));
    assertEquals(Optional.of(new ValueCountFilter(5, null)),
        AbstractSearchResource.valueCountFilter(Optional.empty(), Optional.of(5), Optional.empty()));
    assertEquals(Optional.of(new ValueCountFilter(null, 20)),
        AbstractSearchResource.valueCountFilter(Optional.empty(), Optional.empty(), Optional.of(20)));

    assertThrows(CedarException.class, () ->
        AbstractSearchResource.valueCountFilter(Optional.of(0), Optional.empty(), Optional.empty()));
    assertThrows(CedarException.class, () ->
        AbstractSearchResource.valueCountFilter(Optional.of(2), Optional.of(1), Optional.empty()));
    assertThrows(CedarException.class, () ->
        AbstractSearchResource.valueCountFilter(Optional.of(2), Optional.empty(), Optional.of(5)));
    assertThrows(CedarException.class, () ->
        AbstractSearchResource.valueCountFilter(Optional.empty(), Optional.of(0), Optional.of(5)));
    assertThrows(CedarException.class, () ->
        AbstractSearchResource.valueCountFilter(Optional.empty(), Optional.of(1), Optional.of(0)));
    assertThrows(CedarException.class, () ->
        AbstractSearchResource.valueCountFilter(Optional.empty(), Optional.of(10), Optional.of(5)));
  }

  @Test
  void qFieldsParsesRepeatableAndCommaSeparatedValuesAndRejectsUnknownOrBlank() throws CedarException {
    assertEquals(Set.of(), AbstractSearchResource.parseQFields(null));
    assertEquals(Set.of(), AbstractSearchResource.parseQFields(List.of()));
    assertEquals(Set.of(SearchQueryField.NAME, SearchQueryField.DESCRIPTION, SearchQueryField.IDENTIFIER),
        AbstractSearchResource.parseQFields(List.of("name, description", "identifier,name")));
    for (String bad : List.of("", " ", "title", "NAME", "name,")) {
      assertThrows(CedarException.class, () -> AbstractSearchResource.parseQFields(List.of(bad)), bad);
    }
  }

  @Test
  void userIdsResolveMeUuidPrefixedAndFullIrisAndEnforceLimit() throws CedarException {
    String u2 = "22222222-2222-4222-8222-222222222222";
    String u3 = "33333333-3333-4333-8333-333333333333";
    String full = USER_BASE + "44444444-4444-4444-8444-444444444444";
    assertEquals(List.of(), AbstractSearchResource.parseUserIds("owned_by", List.of(), CURRENT_USER, u -> USER_BASE + u));
    assertEquals(List.of(CURRENT_USER, USER_BASE + u2, USER_BASE + u3, full),
        AbstractSearchResource.parseUserIds("owned_by",
            List.of("me, " + u2, "users/" + u3 + "," + full, "me"), CURRENT_USER, u -> USER_BASE + u));

    for (String bad : List.of("", " ", "not-a-uuid", "users/not-a-uuid", "ftp://example.org/u/1", "https://")) {
      assertThrows(CedarException.class, () ->
          AbstractSearchResource.parseUserIds("owned_by", List.of(bad), CURRENT_USER, u -> USER_BASE + u), bad);
    }
    List<String> twentyOne = new ArrayList<>();
    for (int i = 0; i < 21; i++) {
      twentyOne.add(UUID.randomUUID().toString());
    }
    assertThrows(CedarException.class, () ->
        AbstractSearchResource.parseUserIds("owned_by", List.of(String.join(",", twentyOne)),
            CURRENT_USER, u -> USER_BASE + u));
  }

  @Test
  void categoryIdsAndCategoryMatchValidateIrisAndLimits() throws CedarException {
    String c1 = "https://repo.example/categories/1";
    String c2 = "https://repo.example/categories/2";
    assertEquals(List.of(), AbstractSearchResource.parseCategoryIds(List.of()));
    assertEquals(List.of(c1, c2), AbstractSearchResource.parseCategoryIds(List.of(c1 + "," + c2, c1)));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseCategoryIds(List.of("not-a-url")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseCategoryIds(List.of(" " + c1)));
    List<String> twentyOne = new ArrayList<>();
    for (int i = 0; i < 21; i++) {
      twentyOne.add("https://repo.example/categories/" + i);
    }
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseCategoryIds(twentyOne));

    assertEquals(CategoryMatch.ANY, AbstractSearchResource.parseCategoryMatch(Optional.empty()));
    assertEquals(CategoryMatch.ANY, AbstractSearchResource.parseCategoryMatch(Optional.of("any")));
    assertEquals(CategoryMatch.ALL, AbstractSearchResource.parseCategoryMatch(Optional.of("all")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseCategoryMatch(Optional.of("both")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseCategoryMatch(Optional.of("")));
  }

  @Test
  void terminologyAndRuleKindParsersValidateAndEnforceLimits() throws CedarException {
    assertEquals(List.of("NCIT", "HP", "LOINC"),
        AbstractSearchResource.parseTermTokens("term_source", List.of("NCIT, HP", "LOINC,NCIT")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseTermTokens("term_source", List.of("")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseTermTokens("term_source", List.of("NCIT*")));
    List<String> twentyOne = new ArrayList<>();
    for (int i = 0; i < 21; i++) {
      twentyOne.add("SRC" + i);
    }
    assertThrows(CedarException.class, () ->
        AbstractSearchResource.parseTermTokens("term_source", List.of(String.join(",", twentyOne))));

    assertEquals(List.of("enumerated", "branch", "ontology", "reference", "intersection"),
        AbstractSearchResource.parseRuleKinds(
            List.of("enumerated,branch,ontology", "reference,intersection")));
    assertThrows(CedarAssertionException.class,
        () -> AbstractSearchResource.parseRuleKinds(List.of("value-set")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseRuleKinds(List.of("bogus")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseRuleKinds(List.of("")));
  }

  @Test
  void booleanAnswersAcceptOneToTenPairsAndRefuseMismatchedOrExcessivePairs() throws CedarException {
    assertEquals(List.of(), AbstractSearchResource.parseBooleanAnswers(Optional.empty(), null, List.of(), List.of()));
    List<BooleanAnswerFilter> two = AbstractSearchResource.parseBooleanAnswers(
        Optional.of(TEMPLATE_ID), List.of(TEMPLATE_ID),
        List.of("/a", "/b/c"), List.of("true", "unanswered"));
    assertEquals(2, two.size());
    assertEquals("/a", two.get(0).path());
    assertEquals("unanswered", two.get(1).state());

    // Missing is_based_on, duplicate is_based_on, mismatched count, >10 pairs, invalid state/path.
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseBooleanAnswers(
        Optional.empty(), null, List.of("/a"), List.of("true")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseBooleanAnswers(
        Optional.of(TEMPLATE_ID), List.of(TEMPLATE_ID, TEMPLATE_ID), List.of("/a"), List.of("true")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseBooleanAnswers(
        Optional.of(TEMPLATE_ID), List.of(TEMPLATE_ID), List.of("/a", "/b"), List.of("true")));
    List<String> elevenPaths = new ArrayList<>();
    List<String> elevenAnswers = new ArrayList<>();
    for (int i = 0; i < 11; i++) {
      elevenPaths.add("/f" + i);
      elevenAnswers.add("true");
    }
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseBooleanAnswers(
        Optional.of(TEMPLATE_ID), List.of(TEMPLATE_ID), elevenPaths, elevenAnswers));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseBooleanAnswers(
        Optional.of(TEMPLATE_ID), List.of(TEMPLATE_ID), List.of("/a"), List.of("maybe")));
  }

  @Test
  void folderIdAndIsOpenValidateAndResolveCleanly() throws CedarException {
    assertNull(AbstractSearchResource.parseFolderId(Optional.empty(), v -> v));
    String folder = "https://repo.example/folders/11111111-1111-4111-8111-111111111111";
    assertEquals(folder, AbstractSearchResource.parseFolderId(Optional.of("folders/11111111-1111-4111-8111-111111111111"),
        v -> folder));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseFolderId(Optional.of("bad"),
        v -> { throw new UnresolvableIdentifierException("Invalid folder identifier"); }));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseFolderId(Optional.of("ftp://x/f"),
        v -> "ftp://x/f"));

    assertEquals(Optional.empty(), AbstractSearchResource.parseIsOpen(Optional.empty()));
    assertEquals(Optional.of(true), AbstractSearchResource.parseIsOpen(Optional.of("true")));
    assertEquals(Optional.of(true), AbstractSearchResource.parseIsOpen(Optional.of("TRUE")));
    assertEquals(Optional.of(false), AbstractSearchResource.parseIsOpen(Optional.of("False")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseIsOpen(Optional.of("yes")));
    assertThrows(CedarException.class, () -> AbstractSearchResource.parseIsOpen(Optional.of("")));
  }

  @Test
  void directSharingOnlyTurnsOffForAnyQueryOrAdvancedFilter() throws CedarException {
    var emptyRange = VersionRangeFilter.ALL;
    var emptyCreated = ModifiedDateRange.ALL;
    // True for plain shared-with-me and shared-with-everybody browse views.
    for (var sharing : List.of(SearchSharingFilter.SHARED_WITH_ME, SearchSharingFilter.SHARED_WITH_EVERYBODY)) {
      assertTrue(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          null, null, null, List.of()));
      // Turning on any query (including *) or any content/advanced filter switches to descendant search.
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, "*", Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, "cancer", Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(SearchQueryField.NAME), List.of(),
          List.of(), Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(),
          List.of(), null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of("https://ex/c/1"),
          List.of(), Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(),
          List.of(), null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of("iri"),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.of(ValueCountFilter.exact(2)), List.of(), List.of(), List.of(), emptyRange, emptyCreated,
          List.of(), List.of(), null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of("NCIT"), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of("bioportal"), List.of(), emptyRange, emptyCreated, List.of(),
          List.of(), null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of("ontology"), emptyRange, emptyCreated, List.of(),
          List.of(), null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), VersionRangeFilter.parse("1", null), emptyCreated,
          List.of(), List.of(), null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, new ModifiedDateRange(100L, null),
          List.of(), List.of(), null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(CURRENT_USER),
          List.of(), null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(),
          List.of(CURRENT_USER), null, null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          "https://repo.example/folders/11111111-1111-4111-8111-111111111111", null, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          null, Boolean.TRUE, null, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          null, null, TEMPLATE_ID, List.of()));
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          null, null, null, List.of(new BooleanAnswerFilter(TEMPLATE_ID, "/a", "true"))));
    }
    // Always false for ALL and OWNED_BY_ME.
    for (var sharing : List.of(SearchSharingFilter.ALL, SearchSharingFilter.OWNED_BY_ME)) {
      assertFalse(AbstractSearchResource.isDirectSharingOnly(sharing, null, Set.of(), List.of(), List.of(),
          Optional.empty(), List.of(), List.of(), List.of(), emptyRange, emptyCreated, List.of(), List.of(),
          null, null, null, List.of()));
    }
  }
}
