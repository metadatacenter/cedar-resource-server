package org.metadatacenter.cedar.resource.artifact;

import org.metadatacenter.util.http.ValueConstraintQuery;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarSchemaArtifactId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.http.ProxyUtil;
import org.metadatacenter.util.json.JsonMapper;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

public class ArtifactServerUtil {

  public record ArtifactContent(String content, @Nullable String etag) {
  }

  public static String getSchemaArtifactFromArtifactServer(CedarResourceType resourceType, CedarSchemaArtifactId id, CedarRequestContext context, CedarConfig cedarConfig,
                                                           @Nullable HttpServletResponse response) throws CedarProcessingException {
    return getSchemaArtifactWithEtagFromArtifactServer(resourceType, id, context, cedarConfig, response).content();
  }

  public static ArtifactContent getSchemaArtifactWithEtagFromArtifactServer(CedarResourceType resourceType,
                                                                              CedarSchemaArtifactId id,
                                                                              CedarRequestContext context,
                                                                              CedarConfig cedarConfig,
                                                                              @Nullable HttpServletResponse response)
      throws CedarProcessingException {
    String url = cedarConfig.getMicroserviceUrlUtil().getArtifact().getArtifactTypeWithId(resourceType, id);
    // An outage is thrown as one and keeps its 503; wrapping it made every unreachable artifact
    // server a 500.
    ClassicHttpResponse proxyResponse = new ArtifactServiceClient(cedarConfig).get(url, context);
    String content;
    try {
      HttpEntity entity = proxyResponse.getEntity();
      content = entity == null ? null : EntityUtils.toString(entity, StandardCharsets.UTF_8);
    } catch (Exception e) {
      throw new CedarProcessingException(e);
    }
    int status = proxyResponse.getCode();
    if (status < 200 || status >= 300) {
      throw new ArtifactServerRefusal(status, content);
    }
    if (content == null) {
      throw new CedarProcessingException("The artifact server answered " + status + " with no document");
    }
    if (response != null) {
      ProxyUtil.proxyResponseHeaders(proxyResponse, response);
    }
    String etag = proxyResponse.getFirstHeader(HttpHeaders.ETAG) == null ? null
        : proxyResponse.getFirstHeader(HttpHeaders.ETAG).getValue();
    return new ArtifactContent(content, etag);
  }

  public static Response putSchemaArtifactToArtifactServer(CedarResourceType resourceType, CedarSchemaArtifactId id,
                                                           CedarRequestContext context, String content,
                                                           CedarConfig cedarConfig, @Nullable String expectedEtag)
      throws CedarProcessingException {
    return putSchemaArtifactToArtifactServer(resourceType, id, context, content, cedarConfig, expectedEtag, false);
  }

  public static Response putSchemaArtifactToArtifactServer(CedarResourceType resourceType, CedarSchemaArtifactId id,
                                                           CedarRequestContext context, String content,
                                                           CedarConfig cedarConfig, @Nullable String expectedEtag,
                                                           boolean requireNoInstances) throws CedarProcessingException {
    return putSchemaArtifactToArtifactServer(resourceType, id, context, content, cedarConfig, expectedEtag,
        requireNoInstances, null);
  }

  public static Response putSchemaArtifactToArtifactServer(CedarResourceType resourceType, CedarSchemaArtifactId id,
                                                           CedarRequestContext context, String content,
                                                           CedarConfig cedarConfig, @Nullable String expectedEtag,
                                                           boolean requireNoInstances,
                                                           @Nullable String queryParam) throws CedarProcessingException {
    String url = cedarConfig.getMicroserviceUrlUtil().getArtifact().getArtifactTypeWithId(resourceType, id);
    if (requireNoInstances) {
      if (resourceType != CedarResourceType.TEMPLATE) throw new IllegalArgumentException("Only templates have instance references");
      url += "/inclusion";
    }
    if (queryParam != null && !queryParam.isBlank()) {
      url += (url.indexOf('?') >= 0 ? "&" : "?") + queryParam;
    }
    ClassicHttpResponse templateProxyResponse = new ArtifactServiceClient(cedarConfig).put(url, context, content, expectedEtag);
    return buildPutResponse(templateProxyResponse);
  }

  /**
   * The internal query parameter that tells the artifact server a value-constraint write is a lifecycle
   * transition. Only the resource server sets it, on the two requests below, after its own owner, state,
   * precondition and freeze checks. A caller's request never supplies it: the resource server builds the
   * artifact-server URL itself and never copies a caller's query parameters onto it.
   */
  public static final String VALUE_CONSTRAINT_TRANSITION = ValueConstraintQuery.TRANSITION;

  /** The value-constraint lifecycle transitions the artifact server accepts from the resource server. */
  public enum ValueConstraintTransition {
    /** A conditional PUT that publishes a draft, sent with If-Match. */
    PUBLISH("publish"),
    /** A conditional PUT that changes a draft's pav:version without altering status or content. */
    RENUMBER("renumber"),
    /**
     * A create of a successor draft whose pav:previousVersion identifies a published revision: a POST that mints
     * its identity, or a PUT without If-Match at the identity the caller chose.
     */
    SUCCESSOR("successor"),
    COPY("copy");

    private final String value;

    ValueConstraintTransition(String value) {
      this.value = value;
    }

    public String value() {
      return value;
    }
  }

  /**
   * The artifact-server URL with the transition parameter. The URL must carry no query of its own, so the
   * parameter can never be combined with, or overridden by, another one.
   */
  public static String withValueConstraintTransition(String url, ValueConstraintTransition transition) {
    if (url == null || transition == null) {
      throw new IllegalArgumentException("A value-constraint transition needs a URL and a transition");
    }
    if (url.indexOf('?') >= 0 || url.indexOf('#') >= 0) {
      throw new IllegalArgumentException("A value-constraint transition URL must not carry a query or fragment");
    }
    return url + "?" + VALUE_CONSTRAINT_TRANSITION + "=" + transition.value();
  }

  /**
   * Publishes a value-constraint draft on the artifact server: a PUT of the frozen published document,
   * conditional on the draft's ETag, with the publish transition parameter. The ETag is required, since an
   * unconditional publication could overwrite a write made after the draft was read.
   */
  public static Response putValueConstraintPublicationToArtifactServer(CedarSchemaArtifactId id,
                                                                       CedarRequestContext context, String content,
                                                                       CedarConfig cedarConfig, String expectedEtag)
      throws CedarProcessingException {
    if (expectedEtag == null || expectedEtag.isBlank()) {
      throw new IllegalArgumentException("Publishing a value constraint requires the draft's ETag");
    }
    String url = withValueConstraintTransition(
        cedarConfig.getMicroserviceUrlUtil().getArtifact().getArtifactTypeWithId(CedarResourceType.VALUE_CONSTRAINT, id),
        ValueConstraintTransition.PUBLISH);
    ClassicHttpResponse proxyResponse = new ArtifactServiceClient(cedarConfig).put(url, context, content, expectedEtag);
    return buildPutResponse(proxyResponse);
  }

  /**
   * Renumbers a value-constraint draft on the artifact server: a PUT of the draft with only its
   * {@code pav:version} changed, conditional on the draft's ETag, with the renumber transition parameter.
   */
  public static Response putValueConstraintRenumberToArtifactServer(CedarSchemaArtifactId id,
                                                                    CedarRequestContext context, String content,
                                                                    CedarConfig cedarConfig, String expectedEtag)
      throws CedarProcessingException {
    if (expectedEtag == null || expectedEtag.isBlank()) {
      throw new IllegalArgumentException("Renumbering a value constraint requires the draft's ETag");
    }
    String url = withValueConstraintTransition(
        cedarConfig.getMicroserviceUrlUtil().getArtifact().getArtifactTypeWithId(CedarResourceType.VALUE_CONSTRAINT, id),
        ValueConstraintTransition.RENUMBER);
    ClassicHttpResponse proxyResponse = new ArtifactServiceClient(cedarConfig).put(url, context, content, expectedEtag);
    return buildPutResponse(proxyResponse);
  }

  static Response buildPutResponse(ClassicHttpResponse templateProxyResponse) {
    HttpEntity entity = templateProxyResponse.getEntity();
    int statusCode = templateProxyResponse.getCode();
    if (entity != null) {
      JsonNode responseNode = null;
      try {
        String responseString = EntityUtils.toString(entity, StandardCharsets.UTF_8);
        responseNode = JsonMapper.STRICT_MAPPER.readTree(responseString);
      } catch (Exception e) {
        return Response.status(statusCode).build();
      }
      Response.ResponseBuilder builder = Response.status(statusCode).entity(responseNode);
      if (templateProxyResponse.getFirstHeader(HttpHeaders.ETAG) != null) {
        builder.header(HttpHeaders.ETAG, templateProxyResponse.getFirstHeader(HttpHeaders.ETAG).getValue());
      }
      return builder.build();
    } else {
      return Response.status(statusCode).build();
    }
  }


}
