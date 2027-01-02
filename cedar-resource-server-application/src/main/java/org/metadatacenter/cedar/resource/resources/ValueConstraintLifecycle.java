package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.util.ControlledTermVersionFreezer;
import org.metadatacenter.artifacts.util.StrictValueConstraintFreezer;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.ModelNodeNames;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerArtifactCurrentUserReport;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerSchemaArtifactCurrentUserReport;
import org.metadatacenter.util.http.CedarResponse;

import java.util.function.BiPredicate;

/**
 * The checks and document preparation for the two lifecycle transitions of a standalone value constraint:
 * publication of a draft and creation of a successor draft. Both run through the existing versioning
 * commands, which keep their authentication, ownership, capability, If-Match and version checks. These
 * helpers add what a value constraint needs on top of them.
 *
 * <p>Publication freezes strictly. Every floating terminology release is pinned and every explicit pin
 * is verified, or nothing is written. Inline publication of fields, elements and templates keeps its
 * best-effort freeze and never reaches this class.
 */
final class ValueConstraintLifecycle {

  /** The route kind of the value-constraint publication command. */
  static final String ROUTE_KIND = "value-constraints";

  private ValueConstraintLifecycle() {
  }

  /**
   * Verifies the explicit release pins a draft already carries, and records how many could not be
   * verified because no authoritative answer was available. A pin is accepted only when the trusted
   * check confirms it. Without a trusted check, every pin is refused and counted as unverified, so
   * publication fails closed and can be retried once verification is available.
   */
  static final class PinVerification implements BiPredicate<String, String>, StrictValueConstraintFreezer.PinVerifier {

    private final StrictValueConstraintFreezer.@Nullable PinVerifier trusted;
    private int unverified;
    private int refused;

    private PinVerification(StrictValueConstraintFreezer.@Nullable PinVerifier trusted) {
      this.trusted = trusted;
    }

    /**
     * The verification used until the terminology server offers an exact, trusted lookup of a source
     * release. It refuses every pre-existing pin as unverified.
     */
    static PinVerification unavailable() {
      return new PinVerification(null);
    }

    /**
     * A verification backed by a trusted check of a source acronym and release identifier (BioPortal default).
     */
    static PinVerification backedBy(BiPredicate<String, String> trusted) {
      if (trusted == null) {
        throw new IllegalArgumentException("A backed pin verification needs a trusted check");
      }
      return new PinVerification((system, acronym, versionId) -> trusted.test(acronym, versionId));
    }

    /**
     * A verification backed by a trusted source-explicit check of {@code (sourceSystem, acronym, versionId)}.
     */
    static PinVerification backedBySourceAware(StrictValueConstraintFreezer.PinVerifier trusted) {
      if (trusted == null) {
        throw new IllegalArgumentException("A backed pin verification needs a trusted check");
      }
      return new PinVerification(trusted);
    }

    @Override
    public boolean test(@Nullable String sourceAcronym, @Nullable String versionId) {
      return exists("bioportal", sourceAcronym, versionId);
    }

    @Override
    public boolean exists(@Nullable String sourceSystem, @Nullable String sourceAcronym, @Nullable String versionId) {
      if (sourceSystem == null || sourceSystem.isBlank()
          || sourceAcronym == null || sourceAcronym.isBlank()
          || versionId == null || versionId.isBlank()) {
        refused++;
        return false;
      }
      if (trusted == null) {
        unverified++;
        return false;
      }
      try {
        boolean exists = trusted.exists(sourceSystem, sourceAcronym, versionId);
        if (!exists) {
          refused++;
        }
        return exists;
      } catch (RuntimeException unavailable) {
        unverified++;
        return false;
      }
    }

    /** Pins that could not be checked because no authoritative answer was available. */
    int unverifiedCount() {
      return unverified;
    }

    /** Pins the check answered and refused, or that were malformed. */
    int refusedCount() {
      return refused;
    }
  }

  /** Raised when the freezer changed something other than the lifecycle, new pins and provenance. */
  static final class UnfrozenPublicationException extends Exception {
    UnfrozenPublicationException(String message) {
      super(message);
    }
  }

  /**
   * Refuses a definition about to be published whose references no longer resolve to published coded revisions,
   * or resolve into a cycle or beyond the resolution limits.
   */
  @FunctionalInterface
  interface DependencyCheck {
    void verify(ObjectNode candidate);
  }

  /**
   * The document to publish: a copy of the stored draft at the new version, published, with every
   * floating release pinned, in the values, the exclusions and every intersection. The stored draft is
   * never modified. A draft that references other value constraints is published only if each reference,
   * followed to any depth, still identifies a published coded revision, without a cycle.
   *
   * @throws IllegalStateException         when a release could not be resolved or an explicit pin
   *                                       could not be verified
   * @throws UnfrozenPublicationException when the frozen document differs from the draft in anything
   *                                       other than the lifecycle, new pins and provenance
   */
  static ObjectNode publicationCandidate(ObjectNode storedDraft, ResourceVersion newVersion,
                                         ControlledTermVersionFreezer.VersionResolver resolver,
                                         BiPredicate<String, String> pinExists, DependencyCheck dependencies)
      throws UnfrozenPublicationException {
    ObjectNode candidate = storedDraft.deepCopy();
    candidate.put(ModelNodeNames.PAV_VERSION, newVersion.getValue());
    candidate.put(ModelNodeNames.BIBO_STATUS, BiboStatus.PUBLISHED.getValue());
    if (pinExists instanceof StrictValueConstraintFreezer.PinVerifier sourceAware) {
      StrictValueConstraintFreezer.freeze(candidate, resolver, sourceAware);
    } else {
      StrictValueConstraintFreezer.freeze(candidate, resolver, pinExists);
    }
    if (!StrictValueConstraintFreezer.isFrozenPublication(storedDraft, candidate)) {
      throw new UnfrozenPublicationException("The frozen value constraint differs from its draft in more than its "
          + "lifecycle, new release pins and provenance");
    }
    dependencies.verify(candidate);
    return candidate;
  }

  /**
   * The refusal of a publication whose freeze failed. A release or pin that could not be checked is a
   * retryable dependency failure. A pin the check refused is the caller's to correct.
   */
  static Response freezeRefusal(String id, int skippedResolutions, PinVerification pins, String detail) {
    boolean retryable = skippedResolutions > 0 || pins.unverifiedCount() > 0;
    CedarResponse.CedarResponseBuilder refusal = retryable
        ? CedarResponse.status(CedarResponseStatus.SERVICE_UNAVAILABLE) : CedarResponse.badRequest();
    return refusal
        .id(id)
        .errorKey(CedarErrorKey.PINNED_VERSION_UNAVAILABLE)
        .message(retryable
            ? "A terminology release of the value constraint could not be resolved or verified, so it was not "
                + "published. The draft and its ETag are unchanged; try again later."
            : "An explicit terminology release pin of the value constraint does not exist, so it was not published. "
                + "The draft and its ETag are unchanged.")
        .parameter("id", id)
        .parameter("retryable", retryable)
        .parameter("detail", detail)
        .build();
  }

  /** The refusal of a publication whose freeze changed more than it may. Nothing was written. */
  static Response unfrozenPublicationRefusal(String id) {
    return CedarResponse.internalServerError()
        .id(id)
        .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED)
        .message("Freezing the value constraint changed more than its lifecycle and release pins, so it was not "
            + "published. The draft and its ETag are unchanged.")
        .parameter("id", id)
        .build();
  }

  /**
   * The refusal of a request that sends the internal transition parameter itself, or null. Only the
   * resource server sets the parameter, on its own request to the artifact server.
   */
  static @Nullable Response callerTransitionRefusal(@Nullable MultivaluedMap<String, String> query, String id) {
    return ValueConstraintCopy.callerParameterRefusal(query, id);
  }

  /**
   * The refusal of a publication whose route does not match the artifact's type, or null. A value
   * constraint is published only through its own route, and that route publishes nothing else.
   */
  static @Nullable Response routeRefusal(boolean valueConstraintRoute, @Nullable CedarResourceType graphType, String id) {
    return routeRefusal(valueConstraintRoute, graphType, id, "published", "publication");
  }

  /**
   * The refusal of a draft renumbering whose route does not match the artifact's type, or null. A value
   * constraint is renumbered only through its own version route, and that route renumbers nothing else.
   */
  static @Nullable Response versionRouteRefusal(boolean valueConstraintRoute, @Nullable CedarResourceType graphType, String id) {
    return routeRefusal(valueConstraintRoute, graphType, id, "renumbered", "version");
  }

  private static @Nullable Response routeRefusal(boolean valueConstraintRoute, @Nullable CedarResourceType graphType,
                                                 String id, String verb, String routeLabel) {
    boolean valueConstraint = graphType == CedarResourceType.VALUE_CONSTRAINT;
    if (valueConstraint == valueConstraintRoute) {
      return null;
    }
    return CedarResponse.badRequest()
        .id(id)
        .errorKey(CedarErrorKey.INVALID_ARTIFACT_TYPE)
        .message(valueConstraint
            ? "A value constraint is " + verb + " only through its own " + routeLabel + " route; nothing was changed"
            : "Only a value constraint is " + verb + " through this route; nothing was changed")
        .parameter("id", id)
        .parameter("resourceType", graphType == null ? null : graphType.getValue())
        .build();
  }

  /** The refusal of a lifecycle transition while the deployment disables definition writes, or null. */
  static @Nullable Response writesDisabledRefusal(boolean definitionWrites, CedarErrorKey errorKey) {
    if (definitionWrites) {
      return null;
    }
    return CedarResponse.status(CedarResponseStatus.FORBIDDEN)
        .errorKey(errorKey)
        .errorReasonKey(org.metadatacenter.error.CedarErrorReasonKey.DEFINITION_WRITES_DISABLED)
        .message("Value-constraint definition writes are disabled on this deployment; nothing was written")
        .build();
  }

  /** The refusal of a publication of a draft whose stored document has no ETag to condition on. */
  static Response unconditionalPublicationRefusal(String id) {
    return CedarResponse.internalServerError()
        .id(id)
        .errorKey(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED)
        .message("The value constraint's stored document has no revision validator, so it can not be published "
            + "conditionally; nothing was changed")
        .parameter("id", id)
        .build();
  }

  /**
   * The refusal of a successor draft that does not name an exact published predecessor, or null. The stored
   * document must identify the requested revision exactly, and both stores must agree that it is published at the
   * same version. The successor's own identity is minted by the artifact server, or chosen by the caller in
   * {@code draftId} exactly as for a field, element or template.
   */
  static @Nullable Response successorRefusal(FolderServerArtifactCurrentUserReport report, JsonNode sourceDocument,
                                             String id) {
    JsonNode storedId = sourceDocument.get(ModelNodeNames.JSON_LD_ID);
    JsonNode storedStatus = sourceDocument.get(ModelNodeNames.BIBO_STATUS);
    JsonNode storedVersion = sourceDocument.get(ModelNodeNames.PAV_VERSION);
    boolean exact = storedId != null && storedId.isTextual() && id.equals(storedId.textValue());
    boolean published = storedStatus != null && BiboStatus.PUBLISHED.getValue().equals(storedStatus.textValue());
    boolean agreed = false;
    if (report instanceof FolderServerSchemaArtifactCurrentUserReport schemaReport
        && storedVersion != null && storedVersion.isTextual()) {
      agreed = schemaReport.getPublicationStatus() == BiboStatus.PUBLISHED
          && schemaReport.getVersion() != null
          && storedVersion.textValue().equals(schemaReport.getVersion().getValue());
    }
    if (exact && published && agreed) {
      return null;
    }
    return CedarResponse.badRequest()
        .id(id)
        .errorKey(CedarErrorKey.CREATE_DRAFT_ONLY_FROM_PUBLISHED)
        .message("A value-constraint successor can only be drafted from an exact published revision on which both "
            + "stores agree; nothing was created")
        .parameter("id", id)
        .build();
  }

  /**
   * What the failure of a publication says when the artifact server stored the published document and
   * the graph did not record it. A published document is never put back, so the stores disagree until
   * an administrator repairs the graph record.
   */
  static String graphRepairNeeded(String id, @Nullable String publishedEtag) {
    return "The value constraint's document was published, but the graph did not record the publication. A "
        + "published document is never put back, so the graph record of " + id + " needs repair"
        + (publishedEtag == null || publishedEtag.isBlank() ? "." : " to match the published revision "
        + publishedEtag + ".");
  }
}
