package org.metadatacenter.cedar.resource.resources.swaggermodel;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

import java.util.List;

@Schema(requiredProperties = {"totalCount", "restrictedCount", "references"},
    description = "Permission-scoped list of saved schemas referencing a value-constraint revision.")
public record ValueConstraintReferencesResponse(
    @Schema(minimum = "0", description = "Total number of saved schemas referencing this value-constraint revision.")
    int totalCount,
    @Schema(minimum = "0", description = "Number of referencing schemas the caller does not have permission to read.")
    int restrictedCount,
    @Schema(description = "Referencing schemas the caller is permitted to read.")
    List<ReferencingSchema> references) {

  @JsonInclude(JsonInclude.Include.NON_NULL)
  @Schema(requiredProperties = {"@id", "resourceType"})
  public record ReferencingSchema(
      @JsonProperty("@id") String id,
      @JsonProperty("resourceType") String resourceType,
      @JsonProperty("schema:name") @Nullable String name,
      @JsonProperty("pav:version") @Nullable String version,
      @JsonProperty("bibo:status") @Nullable String status) {}
}
