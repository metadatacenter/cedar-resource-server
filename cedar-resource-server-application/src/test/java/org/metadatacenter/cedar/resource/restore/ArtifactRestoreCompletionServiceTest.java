package org.metadatacenter.cedar.resource.restore;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.resource.ScratchNeo4j;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.environment.CedarEnvironmentVariableProvider;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.SystemComponent;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.context.CedarRequestContextFactory;
import org.metadatacenter.util.test.TestAuthUtil;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The put-back a request makes through the restore service, when there is nothing to put back and when the
 * artifact server cannot be reached. The baseline test environment gives the artifact server a port that
 * nothing listens on, so every put-back here fails before it is answered.
 */
@Tag("integration")
class ArtifactRestoreCompletionServiceTest {

  private static final String PRE_IMAGE = "{\"schema:name\":\"before\"}";
  private static CedarConfig config;
  private static CedarRequestContext admin;

  @BeforeAll
  static void blankDatabase() throws Exception {
    ScratchNeo4j.blank();
    config = CedarConfig.getInstance(CedarEnvironmentVariableProvider.getFor(SystemComponent.SERVER_RESOURCE));
    admin = CedarRequestContextFactory.fromUser(TestAuthUtil.getAdminUser(config));
  }

  @BeforeEach
  void clearDatabase() {
    ScratchNeo4j.clear();
  }

  private static ArtifactRestoreCompletionService service() {
    return new ArtifactRestoreCompletionService(config, TestAuthUtil.getInMemoryUserService(config),
        new Neo4jArtifactRestoreOutbox(GraphDatabase.driver(ScratchNeo4j.boltURI(), AuthTokens.none()), 0));
  }

  /** A write whose restore could not be recorded has no job, and the request has nothing to put back. */
  @Test
  void aRestoreWithoutAJobIsSettled() {
    try (var restores = service()) {
      RestoreOutcome outcome = restores.restoreNow(null, admin);

      assertEquals(RestoreOutcome.State.SETTLED, outcome.state());
      assertNull(outcome.etag());
    }
  }

  /**
   * A put-back the artifact server never answers may still be made, so the job stays recorded for the
   * relay. It is not parked, since an artifact server that was unreachable can come back, and the request
   * is told that the put-back is recorded.
   */
  @Test
  void aPutBackTheArtifactServerNeverAnswersStaysRecordedForTheRelay() {
    try (var restores = service()) {
      String id = config.getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.TEMPLATE);
      ArtifactRestoreJob job = restores.prepare(CedarTemplateId.build(id), CedarResourceType.TEMPLATE, PRE_IMAGE,
          "\"4\"", false);

      RestoreOutcome outcome = restores.restoreNow(job, admin);

      assertEquals(RestoreOutcome.State.RECORDED, outcome.state());
      assertNull(outcome.etag());
      assertEquals(1, restores.getPendingCount(), "the put-back was not left for the relay");
      assertEquals(0, restores.getParkedCount(), "an unanswered put-back was parked for a person");
    }
  }
}
