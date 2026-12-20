package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Documentation-only model of the terminology server's semantic diff, which the diff route relays unchanged.
 */
@Schema(name = "ValueConstraintDiff", description = "How the terms the after value constraint admits differ from those "
    + "the before value constraint admits, each read from local terminology snapshots alone. The counts are exact. "
    + "Each list holds at most 5,000 entries, and truncated says one was cut.")
public record ValueConstraintDiffResponse(
    @Schema(description = "complete when both sides were expanded completely. unavailable when either side cannot be "
        + "read locally or exceeds the expansion ceiling; the lists are then empty and diagnostics says why.",
        allowableValues = {"complete", "unavailable"}, requiredMode = Schema.RequiredMode.REQUIRED)
    String status,
    @Schema(description = "How many terms the before side admits.", requiredMode = Schema.RequiredMode.REQUIRED)
    int beforeTotal,
    @Schema(description = "How many terms the after side admits.", requiredMode = Schema.RequiredMode.REQUIRED)
    int afterTotal,
    @Schema(description = "How many terms both sides admit.", requiredMode = Schema.RequiredMode.REQUIRED)
    int sharedCount,
    @Schema(description = "Whether a side holds more terms than the expansion ceiling of 50,000.",
        requiredMode = Schema.RequiredMode.REQUIRED)
    boolean totalCapped,
    @Schema(description = "Whether any list was cut at 5,000 entries. The counts still count every entry.",
        requiredMode = Schema.RequiredMode.REQUIRED)
    boolean truncated,
    @Schema(description = "How many terms only the after side admits.", requiredMode = Schema.RequiredMode.REQUIRED)
    int addedCount,
    @Schema(description = "How many terms only the before side admits.", requiredMode = Schema.RequiredMode.REQUIRED)
    int removedCount,
    @Schema(description = "How many terms both sides admit that are active before and obsolete after.",
        requiredMode = Schema.RequiredMode.REQUIRED)
    int newlyObsoleteCount,
    @Schema(description = "How many terms both sides admit whose label changed.",
        requiredMode = Schema.RequiredMode.REQUIRED)
    int labelsChangedCount,
    @Schema(description = "How many terms both sides admit through a different hierarchy path or source.",
        requiredMode = Schema.RequiredMode.REQUIRED)
    int pathsChangedCount,
    @Schema(description = "How many terms both sides admit whose obsolete flag or replacement changed.",
        requiredMode = Schema.RequiredMode.REQUIRED)
    int metadataChangedCount,
    @ArraySchema(arraySchema = @Schema(description = "The terms only the after side admits.",
        requiredMode = Schema.RequiredMode.REQUIRED), schema = @Schema(implementation = Member.class))
    List<Member> added,
    @ArraySchema(arraySchema = @Schema(description = "The terms only the before side admits.",
        requiredMode = Schema.RequiredMode.REQUIRED), schema = @Schema(implementation = Member.class))
    List<Member> removed,
    @ArraySchema(arraySchema = @Schema(description = "The terms both sides admit that are active before and obsolete "
        + "after. Each also appears in metadataChanged.", requiredMode = Schema.RequiredMode.REQUIRED),
        schema = @Schema(implementation = Member.class))
    List<Member> newlyObsolete,
    @ArraySchema(arraySchema = @Schema(description = "The terms both sides admit whose label changed.",
        requiredMode = Schema.RequiredMode.REQUIRED), schema = @Schema(implementation = LabelChange.class))
    List<LabelChange> labelsChanged,
    @ArraySchema(arraySchema = @Schema(description = "The IRIs of the terms both sides admit through a different "
        + "hierarchy path or source.", requiredMode = Schema.RequiredMode.REQUIRED))
    List<String> pathsChanged,
    @ArraySchema(arraySchema = @Schema(description = "The terms both sides admit whose obsolete flag or replacement "
        + "changed.", requiredMode = Schema.RequiredMode.REQUIRED), schema = @Schema(implementation = MetadataChange.class))
    List<MetadataChange> metadataChanged,
    @ArraySchema(arraySchema = @Schema(description = "Why the diff is unavailable, each reason prefixed with the side "
        + "it concerns, and anything noticed while reading either side.", requiredMode = Schema.RequiredMode.REQUIRED))
    List<String> diagnostics) {

  @Schema(name = "ValueConstraintDiffMember", description = "A term one side admits, as that side's release holds "
      + "it: the after side for an added or newly obsolete term, the before side for a removed one.")
  public record Member(
      @Schema(description = "The term's IRI.", requiredMode = Schema.RequiredMode.REQUIRED) String iri,
      @Schema(description = "The notation the release declares for the term, else the code its code system derives "
          + "from its IRI.") @Nullable String code,
      @Schema(description = "The term's label in the requested language when the release holds one, else its "
          + "preferred label.") @Nullable String display,
      @Schema(description = "The canonical URI of the term's code system, else the vocabulary's acronym.")
      @Nullable String system,
      @Schema(description = "The identifier of the release the term was read from.") @Nullable String version,
      @Schema(description = "Whether the release marks the term obsolete or retired.",
          requiredMode = Schema.RequiredMode.REQUIRED) boolean inactive) {
  }

  @Schema(name = "ValueConstraintLabelChange", description = "A term both sides admit whose label differs between "
      + "them.")
  public record LabelChange(
      @Schema(description = "The term's IRI.", requiredMode = Schema.RequiredMode.REQUIRED) String iri,
      @Schema(description = "The term's code on the after side.") @Nullable String code,
      @Schema(description = "The canonical URI of the term's code system, else the vocabulary's acronym.")
      @Nullable String system,
      @Schema(description = "The term's label on the before side.") @Nullable String beforeDisplay,
      @Schema(description = "The term's label on the after side.") @Nullable String afterDisplay) {
  }

  @Schema(name = "ValueConstraintMetadataChange", description = "A term both sides admit whose obsolete flag or "
      + "replacement differs between them.")
  public record MetadataChange(
      @Schema(description = "The term's IRI.", requiredMode = Schema.RequiredMode.REQUIRED) String iri,
      @Schema(description = "The term's code on the after side.") @Nullable String code,
      @Schema(description = "The term's label on the after side.") @Nullable String display,
      @Schema(description = "The canonical URI of the term's code system, else the vocabulary's acronym.")
      @Nullable String system,
      @Schema(description = "Whether the before release marks the term obsolete.",
          requiredMode = Schema.RequiredMode.REQUIRED) boolean beforeInactive,
      @Schema(description = "Whether the after release marks the term obsolete.",
          requiredMode = Schema.RequiredMode.REQUIRED) boolean afterInactive,
      @Schema(description = "The term the before release names as its replacement.") @Nullable String beforeReplacedBy,
      @Schema(description = "The term the after release names as its replacement.") @Nullable String afterReplacedBy) {
  }
}
