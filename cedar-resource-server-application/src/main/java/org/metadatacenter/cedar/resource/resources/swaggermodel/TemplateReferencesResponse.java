package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.cedar.resource.deletion.RecursiveFolderDeletion;

import java.util.List;

@Schema(description = "Permission-scoped list of metadata instances based on a template.")
public record TemplateReferencesResponse(
    @Schema(description = "Total number of metadata instances based on this template.")
    long totalCount,
    @Schema(description = "Number of metadata instances the caller does not have permission to read.")
    long restrictedCount,
    @Schema(description = "Metadata instances the caller is permitted to read (up to 50).")
    List<RecursiveFolderDeletion.OutsideInstance> instances) {}
