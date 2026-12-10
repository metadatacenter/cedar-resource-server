package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model indicating whether to force an operation.
 *
 * <p>The regenerate-index command body is read as raw JSON with no fixed Java type on the wire, so
 * this thin bean exists purely to reproduce the {@code ForceRequest} schema that the hand-authored
 * spec exposed. It mirrors that schema exactly.</p>
 */
@Schema(name = "ForceRequest", description = "Force or not.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public class ForceRequest {

  @Schema(name = "force", description = "Force the regeneration, or not")
  private @Nullable Boolean force;

  public @Nullable Boolean getForce() {
    return force;
  }

  public void setForce(Boolean force) {
    this.force = force;
  }
}
