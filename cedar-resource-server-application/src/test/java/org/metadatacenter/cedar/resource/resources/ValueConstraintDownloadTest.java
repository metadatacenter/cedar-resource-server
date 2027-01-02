package org.metadatacenter.cedar.resource.resources;

import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ValueConstraintDownloadTest {
  @ParameterizedTest
  @CsvSource({"application/json,7,json", "application/json,7-json,json", "application/yaml,7-yaml-v2,yaml",
      "application/x-yaml,7-yaml-compact-v3,yaml", "application/n-quads,7-rdf-nquad,nq"})
  void onlyTheSelectedValidatorCanSuppressTheAttachment(String media, String validator, String suffix)
      throws Exception {
    var resource = mock(AbstractResourceServerResource.class, CALLS_REAL_METHODS);
    var request = mock(Request.class);
    EntityTag selected = new EntityTag(validator);
    Response body = Response.ok("content", media).tag(selected).build();
    when(request.evaluatePreconditions(new EntityTag("6"))).thenReturn(Response.notModified());
    var file = AbstractResourceServerResource.attachment(resource.conditionalRead(body, request), "id");
    assertEquals(200, file.getStatus());
    assertEquals(selected, file.getEntityTag());
    assertEquals("attachment; filename=\"id." + suffix + "\"", file.getHeaderString("Content-Disposition"));
    assertEquals("Accept", file.getHeaderString("Vary"));

    when(request.evaluatePreconditions(selected)).thenReturn(Response.notModified());
    var unchanged = AbstractResourceServerResource.attachment(resource.conditionalRead(body, request), "id");
    assertEquals(304, unchanged.getStatus());
    assertEquals(selected, unchanged.getEntityTag());
    assertFalse(unchanged.hasEntity());
    assertEquals("Accept", unchanged.getHeaderString("Vary"));
    assertNull(unchanged.getHeaderString("Content-Disposition"));
  }

  @Test void aRefusalNeverEvaluatesValidators() throws Exception {
    var resource = mock(AbstractResourceServerResource.class, CALLS_REAL_METHODS);
    var request = mock(Request.class);
    var denied = Response.status(403).tag("7").build();
    assertSame(denied, resource.conditionalRead(denied, request));
    verifyNoInteractions(request);
  }
}
