package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for the parameters of a move operation.
 *
 * <p>The move command body is read as raw JSON with no fixed Java type on the wire, so this thin
 * bean exists purely to reproduce the {@code MoveRequest} schema that the hand-authored spec
 * exposed. It mirrors that schema exactly. Properties whose JSON names are not legal Java
 * identifiers (e.g. {@code @id}) are mapped via the {@code name} attribute of
 * {@link ApiModelProperty}.</p>
 */
@Schema(name = "MoveRequest", description = "Parameters of the move operation.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public class MoveRequest {

  @Schema(name = "@id", description = "Unique URL identifier representing the source resource.")
  private @Nullable String id;

  @Schema(name = "targetFolderId", description = "Unique URL identifier representing the target folder where the resource will be moved.")
  private @Nullable String targetFolderId;

  public @Nullable String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public @Nullable String getTargetFolderId() {
    return targetFolderId;
  }

  public void setTargetFolderId(String targetFolderId) {
    this.targetFolderId = targetFolderId;
  }
}
