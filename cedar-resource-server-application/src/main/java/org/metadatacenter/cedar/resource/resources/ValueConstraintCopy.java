package org.metadatacenter.cedar.resource.resources;

import org.metadatacenter.util.http.ValueConstraintQuery;
import org.metadatacenter.error.CedarErrorReasonKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.util.http.CedarResponse;

import java.util.regex.Pattern;

/**
 * The checks and document preparation that the copy command adds for value constraints and for schema
 * artifacts that bind one.
 *
 * <p>A copy of a standalone value constraint starts an independent series. It is a draft at 0.0.1 with no
 * predecessor, whatever the state of its source. The copy records its source in {@code pav:derivedFrom},
 * as a copy of a field does. It belongs to the caller and takes the target folder's grants. Categories
 * are not carried over, which matches a field copy.
 *
 * <p>A copied field, element or template that binds a value constraint is a new use of every revision it
 * references. The copy command authorizes the stored bindings as a new binding write before the artifact
 * server receives the copy. Only then does it add the resource server's own {@link #RESOLVE_BINDINGS}
 * parameter to its request. A caller can never supply that parameter.
 */
final class ValueConstraintCopy {

  /** The internal artifact-server parameter that requests resolution of a verified binding write. */
  static final String RESOLVE_BINDINGS = ValueConstraintQuery.RESOLVE;

  private static final Pattern UUID = Pattern.compile(
      "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

  private ValueConstraintCopy() {
  }

  /**
   * Makes a value constraint read from the artifact server the first draft of a new series: version
   * 0.0.1, draft status and no predecessor. The caller has already applied the preparation every derived
   * write takes, which empties the identifier and removes a DOI.
   */
  static ObjectNode freshSeries(ObjectNode document) {
    document.put(ModelNodeNames.PAV_VERSION, ResourceVersion.ZERO_ZERO_ONE.getValue());
    document.put(ModelNodeNames.BIBO_STATUS, BiboStatus.DRAFT.getValue());
    document.remove(ModelNodeNames.PAV_PREVIOUS_VERSION);
    return document;
  }

  /**
   * The refusal of a copy identity that is not one this deployment mints for value constraints, or null.
   * The collection prefix is checked by the shared identity rule; this adds the UUID suffix the
   * value-constraint routes require, so the copy stays addressable through them.
   */
  static @Nullable Response copyIdRefusal(String collection, String copyId) {
    if (mintedIdentity(collection, copyId)) {
      return null;
    }
    return CedarResponse.badRequest()
        .errorKey(CedarErrorKey.INVALID_DATA)
        .message("The copyId of a value constraint must be " + collection + " followed by a UUID; nothing was written")
        .parameter("copyId", copyId)
        .build();
  }

  /** Whether an identity is one this deployment mints for value constraints: the collection and a UUID. */
  static boolean mintedIdentity(String collection, @Nullable String id) {
    return id != null && id.startsWith(collection) && UUID.matcher(id.substring(collection.length())).matches();
  }

  /**
   * The refusal of a copy request that sends one of the resource server's internal artifact-server
   * parameters itself, or null. The copy never forwards a caller's query, so such a parameter could only
   * be an attempt to opt into a transition or an unverified binding.
   */
  static @Nullable Response callerParameterRefusal(@Nullable MultivaluedMap<String, String> query, String id) {
    if (query == null) {
      return null;
    }
    for (String internal : new String[]{ValueConstraintQuery.OLD_RESOLVE, ValueConstraintQuery.OLD_TRANSITION,
        RESOLVE_BINDINGS, ValueConstraintQuery.RESTORE, ValueConstraintQuery.TRANSITION,
        ValueConstraintQuery.EXACT_VERSION}) {
      if (query.containsKey(internal)) {
        return CedarResponse.badRequest()
            .id(id)
            .errorKey(CedarErrorKey.INVALID_INPUT)
            .message(internal + " is not a request parameter; nothing was written")
            .parameter("id", id)
            .build();
      }
    }
    return null;
  }

  /**
   * Whether the rules of a value constraint use a typed reference to another value constraint, in a
   * positive entry, an intersection operand or an exclusion.
   */
  static boolean hasReferenceOperand(JsonNode document) {
    JsonNode rules = document.path(ModelNodeNames.VALUE_CONSTRAINTS);
    return containsReference(rules);
  }

  private static boolean containsReference(JsonNode node) {
    if (node == null) {
      return false;
    }
    if (node.isObject()) {
      JsonNode type = node.get("type");
      if (type != null && type.isTextual() && "reference".equals(type.textValue())) {
        return true;
      }
      for (JsonNode child : node) {
        if (containsReference(child)) {
          return true;
        }
      }
    } else if (node.isArray()) {
      for (JsonNode child : node) {
        if (containsReference(child)) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * The refusal of a copy of a value constraint whose rules reference other value constraints. Such a copy
   * would make new uses of the referenced revisions, and the copy command has no authorization for
   * reference operands yet.
   */
  static Response referenceOperandRefusal(String id) {
    return CedarResponse.status(CedarResponseStatus.FORBIDDEN)
        .id(id)
        .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED)
        .errorReasonKey(CedarErrorReasonKey.REFERENCE_OPERAND_COPY_UNAVAILABLE)
        .parameter("id", id)
        .message("A value constraint that references other value constraints can not be copied yet; nothing was "
            + "written")
        .build();
  }

  /**
   * The artifact-server URL with the resource server's binding-resolution parameter. Call it only after
   * the caller's bindings were authorized for the requested write.
   */
  static String withResolvedBindings(String url) {
    return withParam(url, RESOLVE_BINDINGS);
  }

  static String withDetachedBindings(String url) {
    return withParam(url, ValueConstraintQuery.DETACH);
  }

  static String withRestoredBindings(String url) {
    return withParam(url, ValueConstraintQuery.RESTORE);
  }

  private static String withParam(String url, String param) {
    if (url == null || url.indexOf('#') >= 0) {
      throw new IllegalArgumentException("A binding-resolution URL needs a target without a fragment");
    }
    return url + (url.indexOf('?') >= 0 ? "&" : "?") + param + "=true";
  }
}
