package org.metadatacenter.cedar.resource.open;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;

/** The listed folder itself, as anyone may read it: its identifier, name and description. */
@Schema(name = "OpenFolderSummary")
public class OpenFolderSummary {

  private final String id;
  private final String name;
  private final @Nullable String description;

  private OpenFolderSummary(String id, String name, @Nullable String description) {
    this.id = id;
    this.name = name;
    this.description = description;
  }

  public static OpenFolderSummary from(FolderServerFolder folder) {
    return new OpenFolderSummary(folder.getId(), folder.getName(), folder.getDescription());
  }

  @JsonProperty("@id")
  public String getId() {
    return id;
  }

  @JsonProperty("schema:name")
  public String getName() {
    return name;
  }

  @JsonProperty("schema:description")
  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  public @Nullable String getDescription() {
    return description;
  }
}
