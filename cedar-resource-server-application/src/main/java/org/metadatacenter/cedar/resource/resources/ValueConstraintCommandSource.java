package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * The value-constraint revisions a non-persisting command can read on the caller's behalf.
 *
 * <p>A submitted identifier is never used as a network address. Only an identity this deployment mints for
 * value constraints is considered, and only after the caller's type permission and read capability are
 * confirmed. The artifact server is then asked for that exact revision. A missing, hidden or foreign revision
 * reads as absent, so a refusal can not reveal whether it exists. Any other answer, or a body larger than the
 * limit, is a retryable verification failure, never a reason to proceed without the rules.
 */
final class ValueConstraintCommandSource implements SchemaBindingWrite.Source {

  static final int MAX_BYTES = 2 * 1024 * 1024;

  private static final Pattern UUID = Pattern.compile(
      "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

  /** Whether the caller may read the revision. Implementations check the type permission and the capability. */
  @FunctionalInterface
  interface Access {
    boolean mayRead(CedarValueConstraintId id) throws CedarException;
  }

  /** Reads the revision from the artifact server with the caller's credentials. */
  @FunctionalInterface
  interface Fetch {
    Answer get(CedarValueConstraintId id) throws IOException, CedarException;
  }

  /** The artifact server's status and at most {@link #MAX_BYTES} + 1 bytes of its body. */
  record Answer(int status, byte @Nullable [] body) {
  }

  private final String collection;
  private final Access access;
  private final Fetch fetch;

  ValueConstraintCommandSource(String collection, Access access, Fetch fetch) {
    this.collection = collection;
    this.access = access;
    this.fetch = fetch;
  }

  @Override
  public @Nullable ObjectNode read(String id) throws IOException, CedarException {
    if (id == null || !id.startsWith(collection) || !UUID.matcher(id.substring(collection.length())).matches()) {
      return null;
    }
    CedarValueConstraintId vid = CedarValueConstraintId.build(id);
    if (!access.mayRead(vid)) {
      return null;
    }
    Answer answer = fetch.get(vid);
    if (answer.status() == 403 || answer.status() == 404) {
      return null;
    }
    byte[] body = answer.body();
    if (answer.status() != 200 || body == null || body.length > MAX_BYTES) {
      throw SchemaBindingWrite.unavailable();
    }
    JsonNode definition = JsonMapper.STRICT_MAPPER.readTree(body);
    if (definition instanceof ObjectNode object) {
      return object;
    }
    throw SchemaBindingWrite.unavailable();
  }
}
