package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(requiredProperties = {"totalCount", "termSources"},
    description = "Vocabularies cited by the value constraints and fields the caller can read.")
public record TermSourcesResponse(
    @Schema(minimum = "0", description = "How many vocabularies match, whatever the limit.")
    long totalCount,
    @Schema(description = "Vocabulary or code-system acronyms, each a value the 'term_source' search parameter accepts. "
        + "The acronym equal to the text comes first, then those that begin with it, then those that contain it. "
        + "Within each group the most widely cited come first.", example = "[\"LOINC\", \"NCIT\"]")
    List<String> termSources) {}
