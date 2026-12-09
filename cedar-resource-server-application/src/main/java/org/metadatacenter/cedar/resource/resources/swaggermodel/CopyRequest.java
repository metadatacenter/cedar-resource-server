package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for the parameters of a copy operation.
 *
 * <p>The copy command body is read as raw JSON with no fixed Java type on the wire, so this thin
 * bean exists purely to reproduce the {@code CopyRequest} schema that the hand-authored spec
 * exposed. It mirrors that schema exactly. Properties whose JSON names are not legal Java
 * identifiers (e.g. {@code @id}) are mapped via the {@code name} attribute of
 * {@link ApiModelProperty}.</p>
 */
@Schema(name = "CopyRequest", description = "Parameters of the copy operation.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public class CopyRequest {

  @Schema(name = "@id", description = "Unique URL identifier representing the source artifact.")
  private @Nullable String id;

  @Schema(name = "targetFolderId", description = "Unique URL identifier representing the target folder that the new artifact will be created in.")
  private @Nullable String targetFolderId;

  @Schema(name = "nameTemplate", description = "Template that will be used to name the new artifact. The variables in the template will be "
          + "interpolated. Currently only one variable is supported, the name of the source artifact as "
          + "'{{name}}'. If no interpolatioin is needed, the new name should be passed.")
  private @Nullable String nameTemplate;

  @Schema(name = "copyId", description = "The full identifier the copy is to have, in the source artifact's "
      + "collection. Optional. A caller that may lose the answer chooses it, so that it can read the outcome by "
      + "it rather than copy again: a repeat finds the identifier taken and answers 412. Example: "
      + "https://repo.metadatacenter.org/template-fields/8bc64ab5-df6b-48c8-8c61-6c016245918e. Without it, "
      + "the server chooses one.")
  private @Nullable String copyId;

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

  public @Nullable String getNameTemplate() {
    return nameTemplate;
  }

  public void setNameTemplate(String nameTemplate) {
    this.nameTemplate = nameTemplate;
  }

  public @Nullable String getCopyId() {
    return copyId;
  }

  public void setCopyId(String copyId) {
    this.copyId = copyId;
  }
}
