package org.metadatacenter.cedar.resource.artifact;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.util.json.JsonMapper;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * The artifact server's refusal of a request a command made of it, carrying the artifact server's own
 * status and reason.
 *
 * <p>A command that reads a document before it writes used to take whatever body came back as the
 * document. A 404 error envelope was then read as an artifact, stamped with a version, and written
 * back, and the caller was told the artifact server refused a document with no {@code @id}. Every
 * read now answers with the document or with this, so the caller hears what the artifact server
 * said, with the status it said it under. A status with no CEDAR equivalent answers as a bad gateway.
 */
public class ArtifactServerRefusal extends CedarProcessingException {

  public ArtifactServerRefusal(int status, @Nullable String body) {
    super(reasonOf(status, body));
    CedarResponseStatus relayed = CedarResponseStatus.fromStatusCode(status);
    errorPack.status(relayed != null ? relayed : CedarResponseStatus.BAD_GATEWAY);
    CedarErrorKey key = errorKeyOf(body);
    if (key != null) {
      errorPack.errorKey(key);
    }
  }

  /**
   * Whether an answer is the artifact server's refusal to change or delete a template because instances
   * reference it. That refusal is a 412, as a write that lost a race is, but nothing replaced the document,
   * and asking again cannot succeed while the instances remain. The body tells the two apart, since only
   * the refusal names this reason.
   */
  public static boolean refusesForInstances(int status, @Nullable String body) {
    JsonNode node = status == 412 ? parsed(body) : null;
    return node != null && Objects.equals(CedarErrorReasonKey.TEMPLATE_REFERENCED_IN_INSTANCES.getValue(),
        node.path("errorReasonKey").asText(null));
  }

  private static @Nullable JsonNode parsed(@Nullable String body) {
    if (body == null || body.isBlank()) {
      return null;
    }
    try {
      return JsonMapper.STRICT_MAPPER.readTree(body);
    } catch (Exception e) {
      return null;
    }
  }

  private static String reasonOf(int status, @Nullable String body) {
    JsonNode node = parsed(body);
    String message = node == null ? null : node.path("message").asText(null);
    return message != null && !message.isBlank() ? message : "The artifact server answered " + status;
  }

  private static @Nullable CedarErrorKey errorKeyOf(@Nullable String body) {
    JsonNode node = parsed(body);
    String value = node == null ? null : node.path("errorKey").asText(null);
    if (value == null) {
      return null;
    }
    for (CedarErrorKey key : CedarErrorKey.values()) {
      if (value.equals(key.getValue())) {
        return key;
      }
    }
    return null;
  }
}
