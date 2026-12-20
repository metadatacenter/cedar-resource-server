package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model of the code mapping the terminology server reports with a code resolution, and accepts
 * back to resolve the code under the same mapping again. The resource server relays it unchanged.
 */
@Schema(name = "ValueConstraintCodeMapping", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
    description = "Everything a code resolution depends on: the release, its notation map, whether codes compare "
        + "case-sensitively, the rule deriving an IRI from a code, and the resolution policy.")
public record ValueConstraintCodeMapping(
    @Schema(description = "The mapping's identifier: a SHA-256 over the other fields.") String id,
    @Schema(description = "The mapping's format.", example = "CEDAR-code-mapping-v1") String format,
    @Schema(description = "The content identity of the release the code was resolved in.") String release,
    @Schema(description = "The digest of the release's notation map.") String notations,
    @Schema(description = "Whether the release's declared codes were captured. When false, only the IRI the code "
        + "system derives from the code was checked.") boolean notationsCaptured,
    @Schema(description = "Whether codes compare case-sensitively; null where the code system says nothing.",
        nullable = true) @Nullable Boolean caseSensitive,
    @Schema(description = "The revision of the resolution policy.") String policy,
    @Schema(description = "The rule deriving an IRI from a code: a code style and an IRI prefix. Null when the code "
        + "system derives none.", nullable = true) @Nullable String derivation) {
}
