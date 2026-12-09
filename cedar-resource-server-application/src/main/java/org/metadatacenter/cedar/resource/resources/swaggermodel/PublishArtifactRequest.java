package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for the info about the publishing process.
 *
 * <p>The publish command body is read as raw JSON with no fixed Java type on the wire, so this thin
 * bean exists purely to reproduce the {@code PublishArtifactRequest} schema that the hand-authored
 * spec exposed. It mirrors that schema exactly. Properties whose JSON names are not legal Java
 * identifiers (e.g. {@code @id}) are mapped via the {@code name} attribute of
 * {@link ApiModelProperty}.</p>
 */
@Schema(name = "PublishArtifactRequest", description = "Info about the publishing process.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public class PublishArtifactRequest {


  @Schema(name = "newVersion", description = "Version string. Must have three positive decimal numbers, separated by period.")
  private @Nullable String newVersion;


  public @Nullable String getNewVersion() {
    return newVersion;
  }

  public void setNewVersion(String newVersion) {
    this.newVersion = newVersion;
  }
}
