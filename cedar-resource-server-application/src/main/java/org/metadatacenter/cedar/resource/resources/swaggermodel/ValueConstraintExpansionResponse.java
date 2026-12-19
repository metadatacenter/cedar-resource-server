package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Documentation-only model of the terminology server's expansion, which the expand routes relay unchanged.
 */
@Schema(name = "ValueConstraintExpansion", description = "One page of the terms a value constraint admits, read from "
    + "local terminology snapshots alone.")
public record ValueConstraintExpansionResponse(
    @Schema(description = "complete when every source was read locally. unavailable when a source, release or "
        + "reference cannot be read locally; members is then empty and diagnostics says why.",
        allowableValues = {"complete", "unavailable"}, requiredMode = Schema.RequiredMode.REQUIRED)
    String status,
    @Schema(description = "How many terms match after the filter and activeOnly, counting at most the ceiling of "
        + "50,000. 0 when the expansion is unavailable.", requiredMode = Schema.RequiredMode.REQUIRED)
    int total,
    @Schema(description = "Whether the expansion stopped at the ceiling, so that more terms may match than total "
        + "counts.", requiredMode = Schema.RequiredMode.REQUIRED)
    boolean totalCapped,
    @Schema(description = "The position of the first member returned.", requiredMode = Schema.RequiredMode.REQUIRED)
    int offset,
    @Schema(description = "The most members one page returns.", requiredMode = Schema.RequiredMode.REQUIRED)
    int limit,
    @ArraySchema(arraySchema = @Schema(description = "The page. Members are ordered active before inactive, then by "
        + "display label ignoring case, then by IRI.", requiredMode = Schema.RequiredMode.REQUIRED),
        schema = @Schema(implementation = Member.class))
    List<Member> members,
    @ArraySchema(arraySchema = @Schema(description = "Why the expansion is unavailable or capped, and anything noticed "
        + "while reading it.", requiredMode = Schema.RequiredMode.REQUIRED))
    List<String> diagnostics) {

  @Schema(name = "ValueConstraintExpansionMember", description = "One term a value constraint admits, as the local "
      + "release it was read from holds it.")
  public record Member(
      @Schema(description = "The term's IRI.", requiredMode = Schema.RequiredMode.REQUIRED) String iri,
      @Schema(description = "The notation the release declares for the term, else the code its code system derives "
          + "from the IRI.") @Nullable String code,
      @Schema(description = "The term's label in the requested language when the release holds one, else its "
          + "preferred label.") @Nullable String display,
      @Schema(description = "The canonical URI of the term's code system, else the vocabulary's acronym.")
      @Nullable String system,
      @Schema(description = "The identifier of the release the term was read from.") @Nullable String version,
      @Schema(description = "Whether the release marks the term obsolete or retired.",
          requiredMode = Schema.RequiredMode.REQUIRED) boolean inactive,
      @Schema(description = "The acronym of the vocabulary the term was read from.") @Nullable String sourceAcronym) {
  }
}
