package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for the body that creates a category.
 *
 * <p>A category create names the parent, the name and the description, and may carry an outside
 * identifier. The server mints the category's own {@code @id}, so the body does not carry one: the
 * {@code Category} schema this used to name lists {@code @id} as well, and the handler refuses it.</p>
 */
@Schema(name = "CategoryCreateRequest", description = "The category to create.",
    additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
    requiredProperties = {"schema:name", "schema:description", "parentCategoryId"})
public class CategoryCreateRequest {

  @Schema(name = "schema:name", description = "Name of the category.")
  private @Nullable String name;

  @Schema(name = "schema:description", description = "Description of the category.")
  private @Nullable String description;

  @Schema(name = "parentCategoryId", description = "Unique URL identifier representing a specific parent category.")
  private @Nullable String parentCategoryId;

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

  public @Nullable String getParentCategoryId() {
    return parentCategoryId;
  }

  public void setParentCategoryId(String parentCategoryId) {
    this.parentCategoryId = parentCategoryId;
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
