package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for a CEDAR category.
 *
 * <p>CEDAR category create/update bodies are read as raw JSON with no fixed Java type on the wire,
 * so this thin bean exists purely to reproduce the {@code Category} schema that the hand-authored
 * spec exposed. It mirrors that schema exactly. Properties whose JSON names are not legal Java
 * identifiers (e.g. {@code @id}, {@code schema:name}) are mapped via the {@code name} attribute of
 * {@link Schema}.</p>
 */
@Schema(name = "Category", description = "A CEDAR category.")
public class Category {

  @Schema(name = "@id", description = "Unique URL identifier representing a specific category.")
  private @Nullable String id;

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

  public @Nullable String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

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
