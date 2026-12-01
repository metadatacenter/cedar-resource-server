package org.metadatacenter.cedar.resource.restore;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.metadatacenter.cedar.resource.ScratchNeo4j;
import org.metadatacenter.model.CedarResourceType;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The compensating write has to outlive the request that needed it, and the process that was
 * serving it. These cover the states it can be found in afterwards.
 */
@Tag("integration")
class Neo4jArtifactRestoreOutboxTest {

  @BeforeAll
  static void blankDatabase() {
    ScratchNeo4j.blank();
  }

  @BeforeEach
  void clearDatabase() {
    // Keep the expensive harness alive, but give every test an empty graph.
    // Each test still owns and closes its outbox drivers, including restart tests.
    ScratchNeo4j.clear();
  }


  @Test
  void completedNewerRevisionRemainsAFenceAfterOutboxRestart() {
    try (var first = new Neo4jArtifactRestoreOutbox(GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      var newer = first.prepare("artifact-fence", CedarResourceType.TEMPLATE, "newer preimage", "\"9\"", false);
      first.remove(newer.jobId());
    }
    try (var restarted = new Neo4jArtifactRestoreOutbox(GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0);
         var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var session = driver.session()) {
      var delayed = restarted.prepare("artifact-fence", CedarResourceType.TEMPLATE, "older preimage", "\"8\"", false);
      assertEquals(0, restarted.count(), "an older response must not create new compensation work");
      var decision = session.writeTransaction(tx -> org.metadatacenter.server.neo4j.ArtifactRestoreTransaction
          .graphDecision(tx, "artifact-fence", delayed.jobId()));
      assertEquals(org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.GraphDecision.SUPERSEDED, decision);
    }
  }

  private static final String PRE_IMAGE = "{\"schema:name\":\"before\"}";

  @Test
  void aPendingRestoreSurvivesRestart() {
    {
      String jobId;
      try (var first = new Neo4jArtifactRestoreOutbox(
          GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
        ArtifactRestoreJob prepared =
            first.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", true);
        jobId = prepared.jobId();
        assertEquals(1, first.count());
      }

      try (var restarted = new Neo4jArtifactRestoreOutbox(
          GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
        ArtifactRestoreJob resumed = restarted.pending(10).get(0);
        assertEquals(jobId, resumed.jobId());
        assertEquals("artifact-1", resumed.resourceId());
        assertEquals(CedarResourceType.TEMPLATE, resumed.resourceType());
        assertEquals(PRE_IMAGE, resumed.preImage());
        assertEquals("\"8\"", resumed.conditionEtag());
        assertTrue(resumed.verbatim(), "a verbatim write has to be put back verbatim");

        restarted.remove(jobId);
        assertEquals(0, restarted.count());
      }
    }
  }

  /**
   * A second failed update moves the document on. The condition has to name where it is now, or the
   * restore can never apply; the content has to stay the oldest one, because that is what the graph
   * still describes.
   */
  @Test
  void asecondFailedUpdateAdvancesTheConditionAndKeepsTheOldestContent() {
    try (var outbox = new Neo4jArtifactRestoreOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false);
      outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, "{\"schema:name\":\"middle\"}", "\"9\"", false);

      assertEquals(1, outbox.count(), "one artifact has one outstanding restore");
      ArtifactRestoreJob job = outbox.pending(10).get(0);
      assertEquals(PRE_IMAGE, job.preImage());
      assertEquals("\"9\"", job.conditionEtag());
    }
  }

  @Test
  void deferringCountsTheAttemptsSoARetryBudgetCanBeSpent() {
    try (var outbox = new Neo4jArtifactRestoreOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      String jobId = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false).jobId();

      assertEquals(1, outbox.defer(jobId));
      assertEquals(2, outbox.defer(jobId));
    }
  }

  /**
   * The put-back is a call to another service made inside a graph transaction. When that transaction
   * fails to commit with an error the driver counts as transient, the call is not sent again at once:
   * the job keeps its started mark, and the next attempt settles it.
   */
  @Test
  void aPutBackIsSentOnceWhenItsOutcomeFailsToCommit() {
    java.util.concurrent.atomic.AtomicBoolean failNextCommit = new java.util.concurrent.atomic.AtomicBoolean();
    try (var outbox = new Neo4jArtifactRestoreOutbox(
             failingCommits(GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), failNextCommit), 0)) {
      var job = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false);
      java.util.concurrent.atomic.AtomicInteger sent = new java.util.concurrent.atomic.AtomicInteger();

      org.junit.jupiter.api.Assertions.assertThrows(org.neo4j.driver.exceptions.TransientException.class,
          () -> outbox.restoreIfPending(job, pending -> {
            sent.incrementAndGet();
            failNextCommit.set(true);
            return 200;
          }));
      assertEquals(1, sent.get(), "the put-back was sent again after its transaction failed to commit");
      assertEquals(1, outbox.count(), "a put-back whose outcome was not recorded stays pending");

      // The document now carries a newer revision, so asking again is answered with 412, which settles it.
      outbox.restoreIfPending(job, pending -> {
        sent.incrementAndGet();
        return 412;
      });
      assertEquals(2, sent.get());
      assertEquals(0, outbox.count());
    }
  }

  /**
   * A driver whose next commit fails with a transient error once {@code failNextCommit} is set, whether
   * the commit ends an explicit transaction or a transaction function the driver would run again.
   */
  private static org.neo4j.driver.Driver failingCommits(org.neo4j.driver.Driver driver,
                                                        java.util.concurrent.atomic.AtomicBoolean failNextCommit) {
    java.util.function.Supplier<RuntimeException> failure = () -> new org.neo4j.driver.exceptions.TransientException(
        "Neo.TransientError.Transaction.DeadlockDetected", "injected by the test");
    return proxy(org.neo4j.driver.Driver.class, driver, (target, method, arguments) -> {
      Object result = method.invoke(target, arguments);
      if (!(result instanceof org.neo4j.driver.Session session)) {
        return result;
      }
      return proxy(org.neo4j.driver.Session.class, session, (s, m, a) -> {
        if (m.getName().equals("writeTransaction") && a.length == 2) {
          @SuppressWarnings("unchecked")
          var work = (org.neo4j.driver.TransactionWork<Object>) a[0];
          return session.writeTransaction(tx -> {
            Object value = work.execute(tx);
            if (failNextCommit.getAndSet(false)) {
              throw failure.get();
            }
            return value;
          }, (org.neo4j.driver.TransactionConfig) a[1]);
        }
        Object value = m.invoke(s, a);
        if (value instanceof org.neo4j.driver.Transaction tx) {
          return proxy(org.neo4j.driver.Transaction.class, tx, (t, tm, ta) -> {
            if (tm.getName().equals("commit") && failNextCommit.getAndSet(false)) {
              throw failure.get();
            }
            return tm.invoke(t, ta);
          });
        }
        return value;
      });
    });
  }

  @FunctionalInterface
  private interface Delegating {
    Object invoke(Object target, java.lang.reflect.Method method, Object[] arguments) throws Throwable;
  }

  private static <T> T proxy(Class<T> type, T target, Delegating handler) {
    return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
        (ignored, method, arguments) -> {
          try {
            return handler.invoke(target, method, arguments == null ? new Object[0] : arguments);
          } catch (java.lang.reflect.InvocationTargetException thrown) {
            throw thrown.getCause();
          }
        }));
  }

  @Test
  void aParkedRestoreStopsBeingRetriedAndStaysFindable() {
    try (var outbox = new Neo4jArtifactRestoreOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      String jobId = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false).jobId();

      outbox.park(jobId, "the artifact server refused the restore with 400");

      assertTrue(outbox.pending(10).isEmpty(), "a parked restore is waiting on a person");
      assertEquals(1, outbox.parkedCount());
      assertEquals(1, outbox.count(), "and it stays recorded, because the stores still disagree");
    }
  }
  @Test
  void committedGraphUpdateRetiresEvenAPreviouslyFetchedRestore() {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jArtifactRestoreOutbox(driver, 0)) {
      var job = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", true);
      var fetched = outbox.pending(10).get(0);
      try (var session = driver.session()) {
        session.writeTransaction(tx -> {
          assertTrue(org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.lockForGraph(tx, job.jobId()));
          tx.run("CREATE (:ReviewArtifact {name: 'after'})").consume();
          org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.remove(tx, job.jobId());
          return null;
        });
      }
      outbox.restoreIfPending(fetched, ignored -> { throw new AssertionError("A committed save must not be restored"); });
      assertEquals(0, outbox.count());
    }
  }

  @Test
  void rolledBackGraphTransactionLeavesTheRestoreAvailable() {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jArtifactRestoreOutbox(driver, 0)) {
      var job = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", true);
      try (var session = driver.session(); var tx = session.beginTransaction()) {
        assertTrue(org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.lockForGraph(tx, job.jobId()));
        org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.remove(tx, job.jobId());
        tx.rollback();
      }
      var calls = new java.util.concurrent.atomic.AtomicInteger();
      outbox.restoreIfPending(job, pending -> {
        assertEquals(PRE_IMAGE, pending.preImage());
        calls.incrementAndGet();
        return 200;
      });
      assertEquals(1, calls.get());
      assertEquals(0, outbox.count());
    }
  }

  @Test
  void anOldRequestCannotRestoreOrRemoveANewerJob() {
    try (var outbox = new Neo4jArtifactRestoreOutbox(GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      var first = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false);
      var next = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, "middle", "\"9\"", false);
      outbox.remove(first.jobId());
      outbox.restoreIfPending(first, ignored -> { throw new AssertionError("Stale job must not run"); });
      assertEquals(next.jobId(), outbox.pending(10).get(0).jobId());
      outbox.restoreIfPending(next, pending -> { assertEquals(PRE_IMAGE, pending.preImage()); return 200; });
      assertEquals(0, outbox.count());
    }
  }

  @Test
  void legacyJobsAreParkedBecauseGraphCompletionIsUnknown() {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none())) {
      try (var session = driver.session()) {
        session.run("CREATE (:CedarArtifactRestoreOutbox {jobId: 'old', resourceId: 'artifact-1'})").consume();
      }
      try (var outbox = new Neo4jArtifactRestoreOutbox(driver, 0)) {
        assertEquals(1, outbox.parkedCount());
        assertTrue(outbox.pending(10).isEmpty());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false));
        assertEquals(1, outbox.count());
      }
    }
  }

  @Test
  void anUncertainRestorePreventsTheOriginalGraphWriteFromCommitting() {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jArtifactRestoreOutbox(driver, 0)) {
      var job = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", true);
      outbox.restoreIfPending(job, ignored -> 503);
      try (var session = driver.session()) {
        boolean admitted = session.writeTransaction(tx ->
            org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.lockForGraph(tx, job.jobId()));
        org.junit.jupiter.api.Assertions.assertFalse(admitted);
      }
      assertEquals(1, outbox.count());
    }
  }

  @Test
  void aSupersededWriterRemainsIdentifiableAfterTheSuccessorCommits() {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jArtifactRestoreOutbox(driver, 0)) {
      var first = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false);
      var next = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, "middle", "\"9\"", false);
      try (var session = driver.session()) {
        session.writeTransaction(tx -> {
          assertEquals(org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.GraphDecision.SUPERSEDED,
              org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.graphDecision(tx, "artifact-1", first.jobId()));
          assertEquals(org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.GraphDecision.READY,
              org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.graphDecision(tx, "artifact-1", next.jobId()));
          org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.remove(tx, next.jobId());
          return null;
        });
        assertEquals(org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.GraphDecision.SUPERSEDED,
            session.writeTransaction(tx -> org.metadatacenter.server.neo4j.ArtifactRestoreTransaction
                .graphDecision(tx, "artifact-1", first.jobId())));
      }
      assertEquals(0, outbox.count());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {200, 503})
  void aCompletedOrUncertainRestoreIsNeverReportedAsSuccessfulSupersession(int restoreStatus) {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jArtifactRestoreOutbox(driver, 0)) {
      var first = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false);
      outbox.restoreIfPending(first, ignored -> restoreStatus);
      outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, "new preimage", "\"9\"", false);
      try (var session = driver.session()) {
        assertEquals(org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.GraphDecision.RESTORED,
            session.writeTransaction(tx -> org.metadatacenter.server.neo4j.ArtifactRestoreTransaction
                .graphDecision(tx, "artifact-1", first.jobId())));
      }
    }
  }

  @Test
  void preparingWhileGraphCompletionDeletesItsJobRetainsTheNewCompensation() throws Exception {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jArtifactRestoreOutbox(driver, 0)) {
      var first = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false);
      var caller = java.util.concurrent.Executors.newSingleThreadExecutor();
      try (var session = driver.session(); var graph = session.beginTransaction()) {
        assertEquals(org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.GraphDecision.READY,
            org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.graphDecision(graph, "artifact-1", first.jobId()));
        org.metadatacenter.server.neo4j.ArtifactRestoreTransaction.remove(graph, first.jobId());
        var entered = new java.util.concurrent.CountDownLatch(1);
        var preparing = caller.submit(() -> {
          entered.countDown();
          return outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, "committed preimage", "\"9\"", false);
        });
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.TimeoutException.class,
            () -> preparing.get(100, java.util.concurrent.TimeUnit.MILLISECONDS));
        graph.commit();
        var next = preparing.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals("committed preimage", next.preImage());
        assertEquals(next.jobId(), outbox.pending(10).get(0).jobId());
        assertEquals(1, outbox.count());
      } finally {
        caller.shutdownNow();
      }
    }
  }

  @Test
  void finishingAFailedRequestKeepsCompensationButDoesNotLeaveALateOutcomeReceipt() {
    try (var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var outbox = new Neo4jArtifactRestoreOutbox(driver, 0)) {
      var job = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false);
      outbox.restoreIfPending(job, ignored -> 503);
      outbox.forgetOutcome(job.jobId());
      assertEquals(1, outbox.count(), "finishing a request must not discard its pending compensation");
      outbox.restoreIfPending(job, ignored -> 200);
      assertEquals(0, outbox.count());
      try (var session = driver.session()) {
        assertEquals(0, session.run("MATCH (o:CedarArtifactRestoreOutcome) RETURN count(o) AS count")
            .single().get("count").asInt());
      }
    }
  }

  /**
   * A job node missing a field it needs is not offered as a job, and it does not keep the relay from the
   * well-formed jobs beside it.
   */
  @Test
  void aJobNodeMissingAFieldIsNotOfferedAndDoesNotHideTheOthers() {
    try (var outbox = new Neo4jArtifactRestoreOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0);
         var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var session = driver.session()) {
      String jobId = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, PRE_IMAGE, "\"8\"", false).jobId();
      session.run("CREATE (:CedarArtifactRestoreOutbox {jobId: 'job-without-a-pre-image', resourceId: 'artifact-2', "
          + "resourceType: 'template', conditionEtag: '\"3\"', verbatim: false, protocolVersion: 2, "
          + "createdAt: 0, nextAttemptAt: 0})").consume();

      var pending = outbox.pending(10);

      assertEquals(1, pending.size(), pending.toString());
      assertEquals(jobId, pending.get(0).jobId());
    }
  }
}
