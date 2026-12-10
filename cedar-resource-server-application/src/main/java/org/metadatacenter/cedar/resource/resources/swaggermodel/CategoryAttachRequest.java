package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for the parameters of an attach/detach category operation.
 *
 * <p>The attach/detach category command body is read as raw JSON with no fixed Java type on the
 * wire, so this thin bean exists purely to reproduce the {@code CategoryAttachRequest} schema that
 * the hand-authored spec exposed. It mirrors that schema exactly.</p>
 */
@Schema(name = "CategoryAttachRequest", description = "Parameters of the attach/detach operation.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public class CategoryAttachRequest {

  @Schema(name = "artifactId", description = "Unique URL identifier representing the artifact.")
  private @Nullable String artifactId;

  @Schema(name = "categoryId", description = "Unique URL identifier representing the category.")
  private @Nullable String categoryId;

  public @Nullable String getArtifactId() {
    return artifactId;
  }

  public void setArtifactId(String artifactId) {
    this.artifactId = artifactId;
  }

  public @Nullable String getCategoryId() {
    return categoryId;
  }

  public void setCategoryId(String categoryId) {
    this.categoryId = categoryId;
  }
}
