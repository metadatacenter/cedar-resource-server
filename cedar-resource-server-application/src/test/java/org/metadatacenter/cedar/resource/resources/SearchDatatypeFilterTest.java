package org.metadatacenter.cedar.resource.resources;

import org.junit.jupiter.api.Test;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.model.folderserver.extract.FolderServerValueConstraintExtract;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.server.search.elasticsearch.worker.ValueCountFilter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The search datatype filter takes one datatype or several separated by commas, in one value or several, and keeps
 * them in order without repeats. A blank or malformed datatype is refused rather than read as no filter.
 */
class SearchDatatypeFilterTest {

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
  void graphDatatypeProjectionEnrichesReadableConstraintsAndNeverDisclosesRedactedEntries() {
    FolderServerValueConstraintExtract readable = new FolderServerValueConstraintExtract();
    readable.setId("https://repo.metadatacenter.orgx/value-constraints/10000000-0000-4000-8000-000000000001");
    readable.setActiveUserCanRead(true);
    FolderServerValueConstraintExtract redacted = new FolderServerValueConstraintExtract();
    redacted.setId("https://repo.metadatacenter.orgx/value-constraints/10000000-0000-4000-8000-000000000002");
    redacted.setActiveUserCanRead(false);

    FolderServerNodeListResponse page = new FolderServerNodeListResponse();
    page.setResources(List.of(readable, redacted));

    List<String> queried = new ArrayList<>();
    AbstractSearchResource.enrichValueConstraintDatatypes(page, ids -> {
      queried.addAll(ids);
      return Map.of(
          readable.getId(), "iri",
          redacted.getId(), "xsd:string");
    });

    assertEquals(List.of(readable.getId()), queried);
    assertEquals("iri", readable.getDatatype());
    assertNull(redacted.getDatatype());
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
}
