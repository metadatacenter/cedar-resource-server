package org.metadatacenter.cedar.resource.open;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;

import java.util.List;

/**
 * One folder in an open folder's breadcrumb. Every segment is itself publicly readable, so it carries the identifier
 * its own listing is read by.
 */
@Schema(name = "OpenPathSegment")
public class OpenPathSegment {

  private final String id;
  private final String name;

  private OpenPathSegment(String id, String name) {
    this.id = id;
    this.name = name;
  }

  public static OpenPathSegment from(FolderServerResourceExtract resource) {
    return new OpenPathSegment(resource.getId(), resource.getName());
  }

  /**
   * The public part of a folder's path, which starts at the highest open folder. The folders above that one are
   * private, and their names, a home folder's among them, stay out of the response. When no segment is marked open,
   * only the listed folder itself, which ends the path, is returned.
   */
  public static List<OpenPathSegment> publicPath(List<FolderServerResourceExtract> path) {
    int first = 0;
    while (first < path.size() - 1 && !Boolean.TRUE.equals(path.get(first).getIsOpen())) {
      first++;
    }
    return path.subList(first, path.size()).stream().map(OpenPathSegment::from).toList();
  }

  @JsonProperty("@id")
  public String getId() {
    return id;
  }

  @JsonProperty("schema:name")
  public String getName() {
    return name;
  }
}
