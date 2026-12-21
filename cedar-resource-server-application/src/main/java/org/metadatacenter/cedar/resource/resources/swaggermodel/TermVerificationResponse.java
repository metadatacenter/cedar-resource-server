package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Documentation-only model of the terminology server's term verification, which the validate-term route relays
 * unchanged.
 */
@Schema(name = "TermVerification", description = "Whether a value constraint admits a term. A semantic check, separate "
    + "from structural validity and from any save policy. An unavailable release, an incomplete lookup or an outage "
    + "answers unavailable, never failed.")
public record TermVerificationResponse(
    @Schema(description = "passed when the value constraint admits the term, failed when it does not, notChecked "
        + "when it states no constraint, and unavailable when the answer could not be established.",
        allowableValues = {"passed", "failed", "notChecked", "unavailable"},
        requiredMode = Schema.RequiredMode.REQUIRED)
    String status,
    @Schema(description = "A code for the outcome, such as controlledTermVerified, controlledTermCodeNotFound, "
        + "semanticNotChecked or semanticUnavailable.", requiredMode = Schema.RequiredMode.REQUIRED)
    String code,
    @Schema(description = "A description of the outcome.", requiredMode = Schema.RequiredMode.REQUIRED)
    String message,
    @Schema(description = "The term that was checked: the termIri as sent, or the term a system and code resolved to. "
        + "Null when the code resolved to no term.", nullable = true)
    @Nullable String iri,
    @Schema(description = "When a code names several terms: each of them, with the status "
        + "it would receive. Absent otherwise.", nullable = true)
    @Nullable List<Candidate> candidates,
    @Schema(ref = "#/components/schemas/CodeEvidence")
    @Nullable Object resolution) {

  public record Candidate(String iri, String status) {}
}
