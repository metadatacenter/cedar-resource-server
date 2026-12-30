package org.metadatacenter.cedar.resource.artifact;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.jupiter.api.Test;
import org.metadatacenter.util.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ArtifactServerUtilTest {

  @Test
  void returnsStatusOnlyWhenArtifactServerResponseIsNotJson() {
    BasicClassicHttpResponse artifactServerResponse = new BasicClassicHttpResponse(422);
    artifactServerResponse.setEntity(new StringEntity("validation failed", ContentType.TEXT_PLAIN));
    artifactServerResponse.addHeader(HttpHeaders.ETAG, "upstream-etag");

    Response response = ArtifactServerUtil.buildPutResponse(artifactServerResponse);

    assertEquals(422, response.getStatus());
    assertFalse(response.hasEntity());
    assertNull(response.getHeaderString(HttpHeaders.ETAG));
  }

  @Test
  void retainsJsonBodyAndEtagForValidArtifactServerResponse() throws Exception {
    BasicClassicHttpResponse artifactServerResponse = new BasicClassicHttpResponse(200);
    artifactServerResponse.setEntity(new StringEntity("{\"status\":\"ok\"}", ContentType.APPLICATION_JSON));
    artifactServerResponse.addHeader(HttpHeaders.ETAG, "upstream-etag");

    Response response = ArtifactServerUtil.buildPutResponse(artifactServerResponse);

    assertEquals(200, response.getStatus());
    assertEquals(JsonMapper.STRICT_MAPPER.readTree("{\"status\":\"ok\"}"), (JsonNode) response.getEntity());
    assertEquals("upstream-etag", response.getHeaderString(HttpHeaders.ETAG));
  }

  @Test
  void addsTheValueConstraintTransitionAsTheOnlyQueryParameter() {
    String base = "http://artifact:9001/value-constraints/https%3A%2F%2Frepo%2Fvalue-constraints%2Fabc";
    assertEquals(base + "?value_constraint_transition=publish", ArtifactServerUtil.withValueConstraintTransition(base,
        ArtifactServerUtil.ValueConstraintTransition.PUBLISH));
    assertEquals(base + "?value_constraint_transition=renumber", ArtifactServerUtil.withValueConstraintTransition(base,
        ArtifactServerUtil.ValueConstraintTransition.RENUMBER));
    assertEquals("http://artifact:9001/value-constraints?value_constraint_transition=successor",
        ArtifactServerUtil.withValueConstraintTransition("http://artifact:9001/value-constraints",
            ArtifactServerUtil.ValueConstraintTransition.SUCCESSOR));
  }

  @Test
  void refusesToCombineTheTransitionWithAnotherQueryOrNothing() {
    assertThrows(IllegalArgumentException.class, () -> ArtifactServerUtil.withValueConstraintTransition(
        "http://artifact/value-constraints?value_constraint_transition=successor",
        ArtifactServerUtil.ValueConstraintTransition.PUBLISH));
    assertThrows(IllegalArgumentException.class, () -> ArtifactServerUtil.withValueConstraintTransition(
        "http://artifact/value-constraints#x", ArtifactServerUtil.ValueConstraintTransition.PUBLISH));
    assertThrows(IllegalArgumentException.class, () -> ArtifactServerUtil.withValueConstraintTransition(
        "http://artifact/value-constraints", null));
  }

  @Test
  void refusesAnUnconditionalValueConstraintPublicationBeforeSendingAnything() {
    // The ETag is checked before the configuration or the client is touched.
    assertThrows(IllegalArgumentException.class, () ->
        ArtifactServerUtil.putValueConstraintPublicationToArtifactServer(null, null, "{}", null, null));
    assertThrows(IllegalArgumentException.class, () ->
        ArtifactServerUtil.putValueConstraintPublicationToArtifactServer(null, null, "{}", null, " "));
    assertThrows(IllegalArgumentException.class, () ->
        ArtifactServerUtil.putValueConstraintRenumberToArtifactServer(null, null, "{}", null, null));
    assertThrows(IllegalArgumentException.class, () ->
        ArtifactServerUtil.putValueConstraintRenumberToArtifactServer(null, null, "{}", null, " "));
  }
}
