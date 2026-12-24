package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for the body that updates a category.
 *
 * <p>The path names the category, so the body carries only what an update may change. Moving a
 * category to another parent is a separate command, and the {@code Category} schema this used to
 * name listed both {@code @id} and {@code parentCategoryId}, neither of which the handler reads.</p>
 */
@Schema(name = "CategoryUpdateRequest", description = "The category properties to change.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public class CategoryUpdateRequest {

  @Schema(name = "schema:name", description = "Name of the category.")
  private @Nullable String name;

  @Schema(name = "schema:description", description = "Description of the category.")
  private @Nullable String description;

  @Schema(name = "schema:identifier", description = "Identifier, used for identifying this object in outside-to-CEDAR systems.")
  private @Nullable String identifier;

  @Schema(name = "attachable", description = "Whether this category can be attached directly to artifacts. Defaults to true on create.")
  private @Nullable Boolean attachable;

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

  public @Nullable String getIdentifier() {
    return identifier;
  }

  public void setIdentifier(String identifier) {
    this.identifier = identifier;
  }

  public @Nullable Boolean getAttachable() {
    return attachable;
  }

  public void setAttachable(@Nullable Boolean attachable) {
    this.attachable = attachable;
  }
}
