package org.metadatacenter.cedar.resource.deletion;

import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.artifact.ArtifactServerRefusal;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarSchemaArtifactId;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
import org.metadatacenter.server.service.UserService;
import org.metadatacenter.util.http.ArtifactServiceClient;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/** Completes durable artifact-deletion jobs synchronously and after process restart. */
public final class ArtifactDeletionCompletionService implements AutoCloseable {

  private static final Logger log = LoggerFactory.getLogger(ArtifactDeletionCompletionService.class);
  private static final int BATCH_SIZE = 25;
  /**
   * How many times a deletion is retried before it is parked. The relay runs every five seconds, so
   * this is a few minutes of trying -- long enough to sit out a restart of the artifact server, and
   * short enough that a job which will never finish stops asking.
   */
  private static final long MAX_ATTEMPTS = 60;
  private final CedarConfig cedarConfig;
  private final UserService userService;
  private final NodeIndexingService nodeIndexingService;
  private final Neo4jArtifactDeletionOutbox outbox;
  private final Object[] completionLocks = createLocks(64);
  private @Nullable ScheduledExecutorService executor;

  private static Object[] createLocks(int stripes) {
    Object[] locks = new Object[stripes];
    for (int i = 0; i < stripes; i++) {
      locks[i] = new Object();
    }
    return locks;
  }

  private Object completionLock(String resourceId) {
    return completionLocks[Math.floorMod(resourceId.hashCode(), completionLocks.length)];
  }
  private @Nullable ScheduledFuture<?> relayTask;

  public ArtifactDeletionCompletionService(CedarConfig cedarConfig,
                                           UserService userService,
                                           NodeIndexingService nodeIndexingService) {
    this(cedarConfig, userService, nodeIndexingService, new Neo4jArtifactDeletionOutbox(cedarConfig));
  }

  ArtifactDeletionCompletionService(CedarConfig cedarConfig,
                                    UserService userService,
                                    NodeIndexingService nodeIndexingService,
                                    Neo4jArtifactDeletionOutbox outbox) {
    this.cedarConfig = cedarConfig;
    this.userService = userService;
    this.nodeIndexingService = nodeIndexingService;
    this.outbox = outbox;
  }

  /**
   * Check the graph and record the intent under the same lock as completion. A late DELETE can
   * still hold a valid-looking ETag after the winner removed both the graph node and its job.
   * Leave any pending index cleanup alone and return null when the graph node is gone.
   */
  public @Nullable ArtifactDeletionJob prepareIfPresent(CedarArtifactId id,
                                                        FolderServiceSession folders,
                                                        @Nullable String artifactEtag,
                                                        boolean artifactDeleted) throws CedarProcessingException {
    synchronized (completionLock(id.getId())) {
      try {
        FolderServerArtifact artifact = folders.findArtifactById(id);
        if (artifact == null) {
          return null;
        }
        CedarSchemaArtifactId previousVersion = artifact instanceof FolderServerSchemaArtifact schema
            ? schema.getPreviousVersion() : null;
        return outbox.prepare(id.getId(), artifact.getType(), artifactEtag,
            JsonMapper.STRICT_MAPPER.writeValueAsString(artifact),
            previousVersion == null ? null : previousVersion.getId(), artifactDeleted);
      } catch (Exception e) {
        throw new CedarProcessingException("The artifact deletion could not be recorded durably", e);
      }
    }
  }

  public void markArtifactDeleted(ArtifactDeletionJob job) {
    outbox.markArtifactDeleted(job.jobId());
  }

  public void abandon(ArtifactDeletionJob job) {
    outbox.remove(job.jobId());
  }

  public void completeAfterArtifactDeletion(ArtifactDeletionJob prepared,
                                            CedarRequestContext context) throws CedarProcessingException {
    completeIfPending(prepared, context);
  }

  /**
   * Finishes graph and search cleanup for a deletion whose artifact is gone, serialized per resource
   * so concurrent callers and the background relay cannot race on the same outbox node.
   *
   * @return {@code true} if this caller deleted the graph node and completed cleanup, or
   *     {@code false} if a concurrent deleter had already removed the graph node (and owns any
   *     remaining index cleanup).
   */
  public boolean completeIfPending(ArtifactDeletionJob prepared,
                                   CedarRequestContext context) throws CedarProcessingException {
    ArtifactDeletionJob job = prepared.artifactDeleted() ? prepared : prepared.withArtifactDeleted();
    synchronized (completionLock(job.resourceId())) {
      try {
        FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(context);
        if (folders.findArtifactById(artifactId(job)) == null) {
          return false;
        }
        complete(job, context);
        return true;
      } catch (Exception e) {
        outbox.defer(job.jobId());
        if (e instanceof CedarProcessingException processingException) {
          throw processingException;
        }
        throw new CedarProcessingException("The durable artifact deletion is pending completion", e);
      }
    }
  }

  /**
   * Finishes the graph and the projections of a deletion whose artifact is gone. A failure is left to the
   * caller, which counts it as one attempt.
   */
  private void complete(ArtifactDeletionJob job, CedarRequestContext context) throws Exception {
    if (!job.graphDeleted()) {
      finishGraph(job, context);
      outbox.markGraphDeleted(job.jobId());
      job = job.withGraphDeleted();
    }
    finishProjections(job, context);
    outbox.remove(job.jobId());
  }

  private void finishGraph(ArtifactDeletionJob job, CedarRequestContext context) {
    FolderServiceSession folders = CedarDataServices.getInstance().getFolderServiceSession(context);
    CedarArtifactId id = artifactId(job);
    if (folders.findArtifactById(id) != null && !folders.deleteResourceById(id)) {
      throw new IllegalStateException("The artifact graph node could not be deleted: " + id);
    }

  }

  private void finishProjections(ArtifactDeletionJob job, CedarRequestContext context) throws Exception {
    CedarArtifactId id = artifactId(job);
    nodeIndexingService.removeDocumentFromIndex(id);
  }

  /** Deletion jobs are recorded only for artifacts, so every job's resource has an artifact identifier. */
  private static CedarArtifactId artifactId(ArtifactDeletionJob job) {
    CedarArtifactId id = CedarArtifactId.build(job.resourceId(), job.resourceType());
    if (id == null) {
      throw new IllegalStateException("The deletion job for " + job.resourceId() + " has the type "
          + job.resourceType() + ", which is not an artifact type");
    }
    return id;
  }

  public synchronized void start() {
    if (executor != null) {
      return;
    }
    executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
      Thread thread = new Thread(runnable, "artifact-deletion-outbox-relay");
      thread.setDaemon(true);
      return thread;
    });
    relayTask = executor.scheduleWithFixedDelay(this::resumeSafely, 5, 5, TimeUnit.SECONDS);
  }

  /** One pass of the relay over the jobs that are due. The scheduler runs it; a test may run it directly. */
  void resumeSafely() {
    try {
      CedarRequestContext admin = CedarRequestContextFactory.fromAdminUser(cedarConfig, userService);
      for (ArtifactDeletionJob original : outbox.pending(BATCH_SIZE)) {
        ArtifactDeletionJob job = original;
        try {
          if (!job.artifactDeleted()) {
            String url = cedarConfig.getMicroserviceUrlUtil().getArtifact().getArtifactTypeWithId(
                job.resourceType(), artifactId(job));
            try (ClassicHttpResponse response = new ArtifactServiceClient(cedarConfig)
                .delete(url, admin, job.artifactEtag(), job.deleteTimeout())) {
              int status = response.getCode();
              String body = response.getEntity() == null ? null
                  : EntityUtils.toString(response.getEntity(), java.nio.charset.StandardCharsets.UTF_8);
              if (status == HttpStatus.SC_PRECONDITION_FAILED) {
                // Both 412s end the deletion, for different reasons: a later write means the caller asked
                // to delete a revision that is gone, and instances that reference a template keep it.
                if (ArtifactServerRefusal.refusesForInstances(status, body)) {
                  log.warn("Abandoning deletion {}: instances reference the template, and the artifact server "
                      + "refuses to delete it", job.resourceId());
                } else {
                  log.warn("Abandoning deletion {} because the artifact advanced beyond {}",
                      job.resourceId(), job.artifactEtag());
                }
                outbox.remove(job.jobId());
                continue;
              }
              if (status != HttpStatus.SC_NO_CONTENT && status != HttpStatus.SC_NOT_FOUND) {
                if (status >= 400 && status < 500) {
                  // The artifact server refused this deletion on its merits, as it does for a
                  // template that stored instances still reference. Sending the identical request
                  // again cannot change that answer, so stop rather than ask every five seconds
                  // for as long as the process lives.
                  log.error("Abandoning deletion {}: the artifact server refused it with {}",
                      job.resourceId(), status);
                  outbox.park(job.jobId(), "Artifact server refused the deletion with " + status);
                  continue;
                }
                throw new IllegalStateException("Artifact server returned " + status);
              }
            }
            outbox.markArtifactDeleted(job.jobId());
            job = job.withArtifactDeleted();
          }
          // Not completeAfterArtifactDeletion, which defers a failed job itself. The catch below defers it
          // too, and deferring it twice spent two attempts of its budget on every pass.
          synchronized (completionLock(job.resourceId())) {
            if (outbox.exists(job.jobId())) {
              complete(job, admin);
            }
          }
        } catch (Exception e) {
          long attempts = outbox.defer(job.jobId());
          if (attempts >= MAX_ATTEMPTS) {
            log.error("Parking deletion {} after {} attempts; it needs attention rather than another"
                + " attempt", job.resourceId(), attempts, e);
            outbox.park(job.jobId(), "No progress after " + attempts + " attempts: " + e);
          } else {
            // A retry that is still within its budget is the mechanism working, not a fault, and
            // logging it as an error leaves this service with an error count that never returns
            // to zero.
            log.warn("Artifact deletion {} remains pending and will be retried (attempt {})",
                job.resourceId(), attempts, e);
          }
        }
      }
    } catch (Exception e) {
      log.error("The durable artifact-deletion outbox could not be processed", e);
    }
  }

  public long getPendingCount() {
    return outbox.count();
  }

  @Override
  public synchronized void close() {
    if (relayTask != null) {
      relayTask.cancel(false);
      relayTask = null;
    }
    if (executor != null) {
      executor.shutdownNow();
      executor = null;
    }
    outbox.close();
  }
}
