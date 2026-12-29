package org.metadatacenter.cedar.resource.resources;

import java.util.Locale;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.cedar.resource.search.IndexJobGuard;
import org.metadatacenter.cedar.resource.search.JobClaim;
import org.metadatacenter.cedar.resource.search.JobStatus;
import org.metadatacenter.cedar.resource.search.Jobs;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.rest.assertion.noun.CedarParameter;
import org.metadatacenter.rest.assertion.noun.CedarRequestBody;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.cedar.resource.security.AdminCommand;
import org.metadatacenter.server.search.util.*;
import org.metadatacenter.server.service.UserService;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;


@Path("/command")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Command")
@SecurityRequirement(name = "api_key")
public class CommandSearchResource extends AbstractResourceServerResource {

  private static final Logger log = LoggerFactory.getLogger(CommandSearchResource.class);
  private static @Nullable UserService userService;

  private static UserService userService() {
    UserService service = userService;
    if (service == null)
      throw new IllegalStateException("The resource server's user service was not injected");
    return service;
  }

  private static final String QUEUED_DESCRIPTION =
      " The work is asynchronous, so this answers as soon as the job is queued rather than once it has been "
          + "done: 202, the job, and a Location header naming it under /jobs. A 200 would say "
          + "the work had finished, which is the one thing this response cannot mean.";

  public CommandSearchResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  public static void injectUserService(UserService us) {
    userService = us;
  }

  /**
   * A rebuild that has been queued rather than performed. The identifier is the claim's
   * own, so the Location names the job this request started even if it has already finished by the
   * time the response is built. The body is that job as {@code GET /jobs/{id}} renders it.
   */
  static Response queued(JobClaim claim) {
    JobStatus job = Jobs.find(claim.id()).orElseThrow();
    return Response.accepted(JsonMapper.STRICT_MAPPER.valueToTree(job)).location(JobsResource.jobUri(claim.id()))
        .build();
  }

  /**
   * A rebuild of this index is already running, so this one does not start. 409 rather than 400: the
   * request is well formed and will be accepted once the running job finishes.
   *
   * <p>A claim past its deadline says so and names the way out, because that is the case in which the
   * caller is otherwise told to wait for a job that may have stopped running hours ago.
   *
   * <p>The refusal names the running job and where to poll it, so a caller that wanted a rebuild has
   * something to wait on rather than only a reason it was refused.
   */
  private static Response alreadyRunning(IndexJobGuard.Index index) {
    IndexJobGuard.Status status = IndexJobGuard.status(index);
    return CedarResponse.conflict()
        .header(HttpHeaders.LOCATION, JobsResource.jobUri(status.jobId()))
        .message("A " + status.command() + " job started at " + status.startedAt()
            + " is still running over the " + index.name().toLowerCase(Locale.ROOT) + " index"
            + (status.overdue()
               ? ", and it has reported no progress for long enough to be believed stopped."
                 + " Reset it with POST /jobs/" + status.jobId() + "/reset"
               : ""))
        .parameter("jobId", status.jobId())
        .parameter("index", index.name())
        .parameter("command", status.command())
        .parameter("startedAt", status.startedAt())
        .parameter("deadlineAt", status.deadlineAt())
        .parameter("overdue", status.overdue())
        .build();
  }

  @POST
  @Timed
  @Path("/regenerate-search-index")
  @Operation(summary = "Regenerate search index.", description = "Regenerate search index. This is an administrative command, you need special permission to run it. "
          + "If there is no need for reindexing, the task will not run. It can be forced using the force "
          + "parameter. While the reindexing runs, the old index is still used for searching. "
          + "Once the new index is ready, the old one will be removed, and the new one will be used for searching. "
          + "The reindexing computes permissions, it can run for a long time." + QUEUED_DESCRIPTION,
      tags = {"Command", "Administration"})
  @RequestBody(description = "Force or not", required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.ForceRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "202", description = "The rebuild was queued",
          content = @Content(schema = @Schema(ref = "#/components/schemas/JobStatus")),
          headers = @Header(name = "Location", description = "Where to poll this job's status.",
              schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A rebuild of this index is already running",
          headers = @Header(name = "Location", description = "Where to poll the running job's status.",
              schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response regenerateSearchIndex() throws CedarException {
    CedarRequestContext c = buildRequestContext();
    AdminCommand.REGENERATE_SEARCH_INDEX.enforce(c);

    CedarRequestBody requestBody = c.request().getRequestBody().mustHaveOnly("force");
    CedarParameter forceParam = requestBody.get("force");
    final boolean force = forceParam.booleanValue();

    Optional<JobClaim> claim = IndexJobGuard.tryStart(IndexJobGuard.Index.SEARCH, "regenerate-search-index");
    if (claim.isEmpty()) {
      return alreadyRunning(IndexJobGuard.Index.SEARCH);
    }

    // The guard created this when it granted the claim, so a poll that arrives before the job's own
    // thread has started still reads a record rather than nothing.
    IndexingProgress progress = IndexJobGuard.progressOf(claim.get()).orElseGet(IndexingProgress::new);

    submitClaimedIndexJob(IndexJobGuard.Index.SEARCH, claim.get(), "search index regeneration", () -> {
      RegenerateSearchIndexTask regenerateIndexTask = new RegenerateSearchIndexTask(cedarConfig);
      CedarRequestContext cedarAdminRequestContext = CedarRequestContextFactory.fromAdminUser(cedarConfig, userService());
      regenerateIndexTask.regenerateSearchIndex(force, cedarAdminRequestContext, progress);
    });

    return queued(claim.get());
  }

  @POST
  @Timed
  @Path("/generate-empty-search-index")
  @Operation(summary = "Empty search index.", description = "Empty search index. This is an administrative command, you need special permission to run it. The "
          + "old index will be deleted and replaced by a new empty one. The search will work, but will not return "
          + "results, since the index will be empty." + QUEUED_DESCRIPTION, tags = {"Command", "Administration"})
  @ApiResponses({
      @ApiResponse(responseCode = "202", description = "The rebuild was queued",
          content = @Content(schema = @Schema(ref = "#/components/schemas/JobStatus")),
          headers = @Header(name = "Location", description = "Where to poll this job's status.",
              schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A rebuild of this index is already running",
          headers = @Header(name = "Location", description = "Where to poll the running job's status.",
              schema = @Schema(type = "string"))),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response generateEmptySearchIndex() throws CedarException {
    CedarRequestContext c = buildRequestContext();
    AdminCommand.GENERATE_EMPTY_SEARCH_INDEX.enforce(c);

    Optional<JobClaim> claim = IndexJobGuard.tryStart(IndexJobGuard.Index.SEARCH, "generate-empty-search-index");
    if (claim.isEmpty()) {
      return alreadyRunning(IndexJobGuard.Index.SEARCH);
    }

    submitClaimedIndexJob(IndexJobGuard.Index.SEARCH, claim.get(), "empty search index generation", () -> {
      GenerateEmptySearchIndexTask task = new GenerateEmptySearchIndexTask(cedarConfig);
      CedarRequestContext cedarAdminRequestContext = CedarRequestContextFactory.fromAdminUser(cedarConfig, userService());
      task.generateEmptySearchIndex(cedarAdminRequestContext);
    });

    return queued(claim.get());
  }

  /**
   * Hands a claimed index job to a thread of its own, releasing the claim if it never gets there.
   *
   * <p>{@link IndexJobGuard#runClaimed} releases the index on every path the job itself can take,
   * but only once the job runs. Between the claim and the job's first instruction sits the executor:
   * creating a thread, and accepting the task. Either can fail, and the claim taken a moment earlier
   * would then be held on behalf of a job that never started, so every subsequent rebuild is refused
   * with a 409 naming a job that is not running until the claim passes its deadline hours later.
   *
   * <p>A failure to start is reported rather than swallowed. Answering 202 for a rebuild that was
   * never scheduled tells the caller the opposite of what happened.
   */
  private static void submitClaimedIndexJob(IndexJobGuard.Index index, JobClaim claim, String description,
                                            IndexJobGuard.Job job) {
    submitClaimedIndexJob(index, claim, description, job, Executors::newSingleThreadExecutor);
  }

  /** The executor is supplied so a test can hand over one that cannot create a thread or take a task. */
  static void submitClaimedIndexJob(IndexJobGuard.Index index, JobClaim claim, String description,
                                    IndexJobGuard.Job job, Supplier<ExecutorService> executors) {
    ExecutorService executor = null;
    try {
      executor = executors.get();
      executor.execute(() -> runClaimedIndexJob(index, claim, description, job));
    } catch (RuntimeException | Error e) {
      IndexJobGuard.finish(index, claim, e);
      log.error("Could not start {}; released the index claim", description, e);
      throw e;
    } finally {
      if (executor != null) {
        executor.shutdown();
      }
    }
  }

  private static void runClaimedIndexJob(IndexJobGuard.Index index, JobClaim claim, String description,
                                         IndexJobGuard.Job job) {
    try {
      IndexJobGuard.runClaimed(index, claim, job);
    } catch (Exception e) {
      log.error("Error in {} executor", description, e);
    }
  }

}
