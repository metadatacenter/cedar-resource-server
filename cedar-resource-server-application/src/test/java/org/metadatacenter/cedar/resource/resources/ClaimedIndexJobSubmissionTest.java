package org.metadatacenter.cedar.resource.resources;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.resource.search.IndexJobGuard;
import org.metadatacenter.cedar.resource.search.JobClaim;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A claim that is never handed to a running job is released rather than held.
 *
 * <p>{@link IndexJobGuard#runClaimed} covers every path the job itself can take, but the claim is
 * taken before the executor exists. A thread that cannot be created, or a task that is refused,
 * leaves the window between the two: without this the index stays claimed on behalf of a job that
 * never started, and every rebuild is refused with a 409 naming it until the claim passes
 * {@link IndexJobGuard#STALL_AFTER} and an operator resets it.
 */
public class ClaimedIndexJobSubmissionTest {

  private static final IndexJobGuard.Index INDEX = IndexJobGuard.Index.SEARCH;

  /**
   * Claims live in process-wide state, the statics of {@link IndexJobGuard}, so a test that ends with
   * an index still claimed decides whether the next one can claim at all. Each method here opens with
   * {@code tryStart().orElseThrow()}, which turns that into a NoSuchElementException naming nothing,
   * and the order methods run in is not fixed: these passed locally and failed on the runner for that
   * reason alone.
   *
   * <p>Clearing the claim before each test makes every one of them start from the state it assumes,
   * whatever ran before it.
   */
  @BeforeEach
  public void releaseAnyClaimLeftByAnotherTest() {
    releaseEveryClaim();
  }

  /** And leaves the same clean state behind, so this class cannot be the one that breaks another. */
  @AfterEach
  public void leaveNoClaimForTheNextTest() {
    releaseEveryClaim();
  }

  /**
   * The no-argument reset weighs the deadline as of now, so it takes back only a claim that is
   * already past its deadline and leaves a fresh one exactly where it is. An instant past every
   * deadline a test could have set takes back every claim, which is what these hooks promise.
   */
  private static void releaseEveryClaim() {
    Instant afterEveryDeadline = Instant.now().plus(IndexJobGuard.STALL_AFTER).plus(IndexJobGuard.STALL_AFTER);
    for (IndexJobGuard.Index index : IndexJobGuard.Index.values()) {
      IndexJobGuard.reset(index, afterEveryDeadline);
    }
  }

  @Test
  public void aRefusedTaskReleasesTheClaim() {
    JobClaim claim = IndexJobGuard.tryStart(INDEX, "regenerate-search-index").orElseThrow();

    ExecutorService refuses = Executors.newSingleThreadExecutor();
    refuses.shutdown();  // a shut-down executor refuses every task it is offered

    assertThrows(RejectedExecutionException.class,
        () -> CommandSearchResource.submitClaimedIndexJob(INDEX, claim, "search index regeneration",
            () -> { }, () -> refuses));

    assertEquals(IndexJobGuard.State.FAILED, IndexJobGuard.status(INDEX).state());
    releaseWhatTheNextJobCanClaim(IndexJobGuard.tryStart(INDEX, "regenerate-search-index"),
        "a task the executor refused must not leave the index claimed");
  }

  @Test
  public void anExecutorThatCannotBeCreatedReleasesTheClaim() {
    JobClaim claim = IndexJobGuard.tryStart(INDEX, "regenerate-search-index").orElseThrow();

    assertThrows(OutOfMemoryError.class,
        () -> CommandSearchResource.submitClaimedIndexJob(INDEX, claim, "search index regeneration",
            () -> { }, () -> { throw new OutOfMemoryError("unable to create native thread"); }));

    IndexJobGuard.Status status = IndexJobGuard.status(INDEX);
    assertEquals(IndexJobGuard.State.FAILED, status.state());
    assertTrue(status.failure().contains("unable to create native thread"), status.failure());
    releaseWhatTheNextJobCanClaim(IndexJobGuard.tryStart(INDEX, "regenerate-search-index"),
        "a thread that could not be created must not leave the index claimed");
  }

  @Test
  public void aSubmittedJobKeepsTheClaimUntilItRuns() throws Exception {
    JobClaim claim = IndexJobGuard.tryStart(INDEX, "regenerate-search-index").orElseThrow();

    ExecutorService executor = Executors.newSingleThreadExecutor();
    CommandSearchResource.submitClaimedIndexJob(INDEX, claim, "search index regeneration",
        () -> { }, () -> executor);

    executor.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS);
    assertEquals(IndexJobGuard.State.COMPLETE, IndexJobGuard.status(INDEX).state(),
        "a job that ran to completion reports complete and leaves the index free");
  }

  /**
   * The guard is process-wide, so a claim taken to prove the index was released has to be given back
   * before the next test runs.
   */
  private void releaseWhatTheNextJobCanClaim(Optional<JobClaim> claim, String message) {
    assertTrue(claim.isPresent(), message);
    IndexJobGuard.finish(INDEX, claim.get(), null);
  }
}
