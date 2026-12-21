package org.metadatacenter.cedar.resource.deletion;

import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.http.HttpTimeouts;
import org.jspecify.annotations.Nullable;

/** Durable state needed to finish a deletion after the initiating HTTP request has gone away. */
public record ArtifactDeletionJob(String jobId,
                                  String resourceId,
                                  CedarResourceType resourceType,
                                  @Nullable String artifactEtag,
                                  String graphSnapshotJson,
                                  @Nullable String previousVersionId,
                                  boolean artifactDeleted,
                                  boolean graphDeleted) {

  /** The reference check on a value constraint can take the full batch request budget. */
  public HttpTimeouts deleteTimeout() {
    return resourceType == CedarResourceType.VALUE_CONSTRAINT ? HttpTimeouts.BATCH : HttpTimeouts.INTERACTIVE;
  }

  ArtifactDeletionJob withArtifactDeleted() {
    return new ArtifactDeletionJob(jobId, resourceId, resourceType, artifactEtag, graphSnapshotJson,
        previousVersionId, true, graphDeleted);
  }

  ArtifactDeletionJob withGraphDeleted() {
    return new ArtifactDeletionJob(jobId, resourceId, resourceType, artifactEtag, graphSnapshotJson,
        previousVersionId, artifactDeleted, true);
  }
}
