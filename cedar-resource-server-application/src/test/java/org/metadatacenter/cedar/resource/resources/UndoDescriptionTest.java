package org.metadatacenter.cedar.resource.resources;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.model.SystemComponent;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A failure answered after an undo keeps a body that is not a JSON object. Such a body has no message to
 * add the undo to, so it reaches the client as it was, even when it arrived as a stream that reading it
 * consumed.
 */
class UndoDescriptionTest {

  private static final String BODY = "<html><body>The artifact server is unavailable.</body></html>";

  @Test
  void aStreamedBodyThatIsNotJsonIsKeptWhole() {
    CedarConfig config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    AbstractResourceServerResource resource = new AbstractResourceServerResource(config, null) {
      {
        response = (HttpServletResponse) Proxy.newProxyInstance(HttpServletResponse.class.getClassLoader(),
            new Class<?>[] {HttpServletResponse.class}, (proxy, method, arguments) -> null);
      }
    };
    Response failure = Response.status(Response.Status.BAD_GATEWAY)
        .entity(new ByteArrayInputStream(BODY.getBytes(StandardCharsets.UTF_8)))
        .type(MediaType.TEXT_HTML_TYPE).build();

    Response described = resource.describeUndo(failure,
        new AbstractResourceServerResource.Undo("The write was undone.", null));

    assertEquals(BODY, described.getEntity());
    assertEquals(Response.Status.BAD_GATEWAY.getStatusCode(), described.getStatus());
    assertEquals(MediaType.TEXT_HTML, described.getHeaderString(HttpHeaders.CONTENT_TYPE));
  }
}
