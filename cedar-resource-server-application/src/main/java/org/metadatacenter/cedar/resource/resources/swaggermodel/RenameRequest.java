package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.util.http.NameLength;

/**
 * Documentation-only model for the parameters of a rename operation.
 *
 * <p>The rename command body is read as raw JSON with no fixed Java type on the wire, so this thin
 * bean exists purely to reproduce the {@code RenameRequest} schema that the hand-authored spec
 * exposed. It mirrors that schema exactly. Properties whose JSON names are not legal Java
 * identifiers (e.g. {@code schema:name}, {@code schema:description}) are mapped via the
 * {@code name} attribute of {@link Schema}.</p>
 */
@Schema(name = "RenameRequest", description = "Parameters of the rename operation.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public class RenameRequest {


  @Schema(name = "schema:name", maxLength = NameLength.MAX, description = "New name of the resource.")
  private @Nullable String name;

  @Schema(name = "schema:description", description = "New description of the resource.")
  private @Nullable String description;


  public @Nullable String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public @Nullable String getDescription() {
    return description;
  }

  public void setDescription(String description) {
    this.description = description;
  }
}
