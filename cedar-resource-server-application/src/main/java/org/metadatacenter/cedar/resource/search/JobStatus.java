package org.metadatacenter.cedar.resource.search;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.metadatacenter.server.search.util.IndexingProgress;
import org.jspecify.annotations.Nullable;

/**
 * One job as {@code GET /jobs/{id}} reports it, whatever kind of job it is.
 *
 * <p>Every server that runs jobs answers in this shape, so a caller polls a search index rebuild and
 * the worker's inclusion-subgraph regeneration the same way. The fields after {@code failure} belong
 * to one kind each and are absent for the others.
 */
public record JobStatus(@Nullable String jobId, String kind, @Nullable String command, State state, @Nullable String startedAt,
                        @Nullable String finishedAt, @Nullable String deadlineAt, boolean overdue, @Nullable String failure,
                        @JsonInclude(JsonInclude.Include.NON_NULL) IndexingProgress.@Nullable Snapshot progress) {

  /** The kind of job this server runs, as {@code kind} and the listing's filter spell it. */
  public static final String SEARCH_INDEX = "search-index";

  /** Where a job ended up. A job is never idle: an index nothing has run over has no job. */
  public enum State {
    QUEUED, RUNNING, COMPLETE, FAILED, ABANDONED, INTERRUPTED
  }

  static JobStatus of(IndexJobGuard.Status status) {
    return new JobStatus(status.jobId(), SEARCH_INDEX, status.command(), State.valueOf(status.state().name()),
        status.startedAt(), status.finishedAt(), status.deadlineAt(), status.overdue(), status.failure(),
        status.progress());
  }

}
