package org.metadatacenter.cedar.resource.deletion;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.metadatacenter.cedar.resource.ScratchNeo4j;
import org.metadatacenter.config.OutboundCallClassConfig;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.http.HttpTimeouts;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;

import java.util.List;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("integration")
class Neo4jArtifactDeletionOutboxTest {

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
  void relayWaitsForTheInitialValueConstraintDeleteButDoesNotDelayGraphCleanup() {
    var batch = new OutboundCallClassConfig(2_000, 4_000, 90_000, 10, 20);
    var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
    try (var outbox = new Neo4jArtifactDeletionOutbox(driver, 30_000, batch);
         var session = driver.session()) {
      var definition = outbox.prepare("definition", CedarResourceType.VALUE_CONSTRAINT, "\"3\"", "{}", null, false);
      var ordinary = outbox.prepare("template", CedarResourceType.TEMPLATE, "\"2\"", "{}", null, false);
      outbox.prepare("graph-only", CedarResourceType.VALUE_CONSTRAINT, "\"1\"", "{}", null, true);
      assertSame(HttpTimeouts.BATCH, definition.deleteTimeout());
      assertSame(HttpTimeouts.INTERACTIVE, ordinary.deleteTimeout());
      var delays = session.run("MATCH (e:CedarArtifactDeletionOutbox) RETURN e.resourceId AS id, "
          + "e.nextAttemptAt - e.createdAt AS delay ORDER BY id").list(r -> r.get("delay").asLong());
      assertEquals(List.of(126_000L, 30_000L, 30_000L), delays);

      // Advance each job by the same amount without a wall-clock sleep.
      session.run("MATCH (e:CedarArtifactDeletionOutbox) SET e.nextAttemptAt = e.nextAttemptAt - 35000").consume();
      assertEquals(List.of("graph-only", "template"),
          outbox.pending(10).stream().map(ArtifactDeletionJob::resourceId).sorted().toList());
      session.run("MATCH (e:CedarArtifactDeletionOutbox) SET e.nextAttemptAt = e.nextAttemptAt - 100000").consume();
      assertEquals(3, outbox.pending(10).size());
    }
  }

  @Test
  void deletionSurvivesRestartAndRetainsEachCompletedStage() {
    {
      String jobId;
      try (var first = new Neo4jArtifactDeletionOutbox(
          GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
        ArtifactDeletionJob prepared = first.prepare("artifact-1", CedarResourceType.TEMPLATE,
            "\"7\"", "{\"resourceType\":\"template\"}", "artifact-0", false);
        jobId = prepared.jobId();
        assertFalse(prepared.artifactDeleted());
        assertEquals(1, first.count());
        first.markArtifactDeleted(jobId);
      }

      try (var restarted = new Neo4jArtifactDeletionOutbox(
          GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
        ArtifactDeletionJob resumed = restarted.pending(10).get(0);
        assertEquals(jobId, resumed.jobId());
        assertEquals("artifact-1", resumed.resourceId());
        assertEquals("\"7\"", resumed.artifactEtag());
        assertTrue(resumed.artifactDeleted());
        assertFalse(resumed.graphDeleted());

        restarted.markGraphDeleted(jobId);
      }

      try (var restartedAgain = new Neo4jArtifactDeletionOutbox(
          GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
        ArtifactDeletionJob projectionsPending = restartedAgain.pending(10).get(0);
        assertTrue(projectionsPending.graphDeleted());
        restartedAgain.remove(jobId);
        assertEquals(0, restartedAgain.count());
      }
    }
  }

  @Test
  void deferringCountsTheAttemptsSoARetryBudgetCanBeSpent() {
    try (var outbox = new Neo4jArtifactDeletionOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      String jobId = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, "\"7\"",
          "{\"resourceType\":\"template\"}", null, false).jobId();

      assertEquals(1, outbox.defer(jobId));
      assertEquals(2, outbox.defer(jobId));
      assertEquals(3, outbox.defer(jobId));
    }
  }

  /**
   * A refused deletion leaves the artifact in place, so the job is kept and made visible rather
   * than dropped. What must stop is the asking.
   */
  @Test
  void aParkedJobStopsBeingOfferedButStaysInTheOutbox() {
    try (var outbox = new Neo4jArtifactDeletionOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      String jobId = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, "\"7\"",
          "{\"resourceType\":\"template\"}", null, false).jobId();
      assertEquals(1, outbox.pending(10).size());

      outbox.park(jobId, "Artifact server refused the deletion with 400");

      assertTrue(outbox.pending(10).isEmpty(), "a parked job must not be retried");
      assertEquals(1, outbox.count(), "the job is kept so the refusal can be found");
      assertEquals(1, outbox.parkedCount());
    }
  }

  @Test
  void parkingOneJobLeavesTheOthersRunning() {
    try (var outbox = new Neo4jArtifactDeletionOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      String refused = outbox.prepare("artifact-1", CedarResourceType.TEMPLATE, "\"7\"",
          "{\"resourceType\":\"template\"}", null, false).jobId();
      outbox.prepare("artifact-2", CedarResourceType.TEMPLATE, "\"8\"",
          "{\"resourceType\":\"template\"}", null, false);

      outbox.park(refused, "Artifact server refused the deletion with 400");

      assertEquals(1, outbox.pending(10).size());
      assertEquals("artifact-2", outbox.pending(10).get(0).resourceId());
      assertEquals(1, outbox.parkedCount());
    }
  }

  @Test
  void concurrentPreparationUsesOneJobPerArtifact() {
    try (var outbox = new Neo4jArtifactDeletionOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      ArtifactDeletionJob first = outbox.prepare("artifact-2", CedarResourceType.INSTANCE,
          "\"3\"", "{\"resourceType\":\"instance\"}", null, false);
      ArtifactDeletionJob repeated = outbox.prepare("artifact-2", CedarResourceType.INSTANCE,
          "\"4\"", "{\"resourceType\":\"instance\"}", null, false);
      assertEquals(first.jobId(), repeated.jobId());
      assertEquals("\"3\"", repeated.artifactEtag(), "the first accepted deletion controls the saga");
      assertEquals(1, outbox.count());
    }
  }

  /**
   * Preparation merges on the artifact's identifier, and two merges racing each other create two nodes
   * unless the store refuses the second. Opening the outbox makes the store refuse it.
   */
  @Test
  void theStoreRefusesASecondJobForOneArtifact() {
    try (var outbox = new Neo4jArtifactDeletionOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0);
         var driver = GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none());
         var session = driver.session()) {
      outbox.prepare("artifact-3", CedarResourceType.TEMPLATE, "\"3\"", "{\"resourceType\":\"template\"}", null, false);

      org.junit.jupiter.api.Assertions.assertThrows(org.neo4j.driver.exceptions.ClientException.class,
          () -> session.run("CREATE (:CedarArtifactDeletionOutbox {resourceId: 'artifact-3'})").consume());
      assertEquals(1, outbox.count());
    }
  }

  @Test
  void concurrentRemovalNeverReturnsAPropertylessDeletionJob() throws Exception {
    try (var outbox = new Neo4jArtifactDeletionOutbox(
             GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0)) {
      var executor = Executors.newFixedThreadPool(2);
      int sawTheJob = 0;
      try {
        for (int iteration = 0; iteration < 100; iteration++) {
          ArtifactDeletionJob prepared = outbox.prepare("racing-artifact", CedarResourceType.ELEMENT,
              "\"9\"", "{\"resourceType\":\"element\"}", null, true);
          var pending = executor.submit(() -> outbox.pending(10));
          var removed = executor.submit(() -> outbox.remove(prepared.jobId()));
          List<ArtifactDeletionJob> read = pending.get();
          if (!read.isEmpty()) {
            sawTheJob++;
          }
          for (ArtifactDeletionJob job : read) {
            assertEquals(prepared.jobId(), job.jobId());
            assertEquals("racing-artifact", job.resourceId());
            assertEquals(CedarResourceType.ELEMENT, job.resourceType());
          }
          removed.get();
        }
      } finally {
        executor.shutdownNow();
      }
      // An iteration whose removal won returned nothing and checked nothing. At least one read must have
      // found the job, or the race was never observed.
      assertTrue(sawTheJob > 0, "no read found the job, so no field was checked");
      assertEquals(0, outbox.count());
    }
  }
}
