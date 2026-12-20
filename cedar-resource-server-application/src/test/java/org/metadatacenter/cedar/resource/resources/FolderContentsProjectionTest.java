package org.metadatacenter.cedar.resource.resources;

import org.junit.jupiter.api.Test;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.util.http.PagedSortedTypedQuery;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class FolderContentsProjectionTest {
  @Test
  void emptyPathDoesNotPreventReturningOnlyTheRequestedFields() {
    var session = mock(FolderServiceSession.class);
    var query = mock(PagedSortedTypedQuery.class);
    when(query.getLimit()).thenReturn(10);
    var folder = CedarFolderId.build("folder");
    var fields = List.of("@id", "resourceType");
    List<Map<String, Object>> rows = List.of(Map.of("@id", "child", "resourceType", "folder"));
    when(session.findFolderContentsExtractMap(eq(folder), any(), eq(fields))).thenReturn(rows);
    when(session.findFolderContentsCount(eq(folder), any())).thenReturn(1L);

    var response = FolderContentsResource.findFolderContentsAsMaps(session, folder, "http://localhost/folder",
        List.of(), query, fields);
    assertEquals(List.of(), response.getPathInfo());
    assertEquals(rows, response.getResources());
    assertEquals(1L, response.getTotalCount());
  }
}
