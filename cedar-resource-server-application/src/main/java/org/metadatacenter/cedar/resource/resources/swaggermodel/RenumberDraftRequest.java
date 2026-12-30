package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for renumbering a head draft artifact.
 *
 * <p>The draft-version patch body is read as raw JSON with no fixed Java type on the wire, so this
 * thin bean exists to publish a closed request schema in OpenAPI.</p>
 */
@Schema(name = "RenumberDraftRequest", description = "Target semantic version for the head draft.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public class RenumberDraftRequest {

  @Schema(name = "newVersion", requiredMode = Schema.RequiredMode.REQUIRED,
      description = "Semantic version string (three non-negative decimal numbers separated by periods, above 0.0.0, "
          + "and strictly greater than the published predecessor's version when one exists).")
  private @Nullable String newVersion;

  public @Nullable String getNewVersion() {
    return newVersion;
  }

  public void setNewVersion(String newVersion) {
    this.newVersion = newVersion;
  }
}
