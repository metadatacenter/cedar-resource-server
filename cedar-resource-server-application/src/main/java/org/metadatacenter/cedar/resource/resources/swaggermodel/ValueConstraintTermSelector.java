package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for the body of {@code POST /value-constraints/{id}/validate-term}.
 *
 * <p>The route reads the body as raw JSON so that it can refuse an unknown key, or a body that mixes the two ways of
 * identifying a term, with a precise message. This record reproduces that contract in the published schema.
 */
@Schema(name = "ValueConstraintTermSelector", additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
    description = "The term to check: termIri alone, or system and code with an optional version and codeMapping. A "
        + "body that sends termIri together with system, code, version or codeMapping, that sends neither form, or "
        + "that holds any other key is refused.")
public record ValueConstraintTermSelector(
    @Schema(description = "The exact identifier of the term to check: an absolute IRI.", nullable = true,
        example = "http://purl.obolibrary.org/obo/HP_0000118")
    @Nullable String termIri,
    @Schema(description = "The code system that code belongs to: a canonical code system URI, which may carry an "
        + "inline |version, or the acronym of a locally served vocabulary. Sent with code.", nullable = true,
        example = "http://purl.obolibrary.org/obo/hp.owl")
    @Nullable String system,
    @Schema(description = "A code of system. Sent with system.", nullable = true, example = "HP:0000118")
    @Nullable String code,
    @Schema(description = "The release of system to read: a release identifier, tag or release date. Without it the "
        + "latest release held is read. Sent only with system and code.", nullable = true)
    @Nullable String version,
    @Schema(description = "The code mapping an earlier answer reported in resolution.codeMapping: its id, or the "
        + "whole value. The code is resolved under that mapping again, so the answer is the one recorded, or "
        + "unavailable when the mapping is no longer held. A whole value names its release, so version may be "
        + "omitted. Sent only with system and code.", nullable = true,
        oneOf = {String.class, ValueConstraintCodeMapping.class})
    @Nullable Object codeMapping) {
}
