package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a lifecycle refusal tells its caller. A retryable freeze failure invites a retry and an invalid pin
 * does not. A route refusal says which of the two routes was misused, and an unknown graph type is still
 * refused. A graph repair message cites a published revision only when one is known.
 */
class ValueConstraintLifecycleRefusalTest {

  private static final String ID = "https://repo.metadatacenter.orgx/value-constraints/10000000-0000-4000-8000-000000000001";

  @Test
  void onlyARetryableFreezeFailureInvitesARetry() {
    ValueConstraintLifecycle.PinVerification unverified = ValueConstraintLifecycle.PinVerification.unavailable();
    unverified.test("OBI", "1");
    JsonNode retryable = body(ValueConstraintLifecycle.freezeRefusal(ID, 0, unverified, "unverified"));
    assertTrue(retryable.path("message").asText().contains("try again later"), retryable.toString());
    assertTrue(retryable.findValue("retryable").asBoolean(), retryable.toString());

    ValueConstraintLifecycle.PinVerification refused = ValueConstraintLifecycle.PinVerification.backedBy((a, v) -> false);
    refused.test("OBI", "missing");
    JsonNode invalid = body(ValueConstraintLifecycle.freezeRefusal(ID, 0, refused, "refused"));
    String message = invalid.path("message").asText();
    assertTrue(message.contains("does not exist"), invalid.toString());
    assertFalse(message.contains("try again"), invalid.toString());
    assertFalse(invalid.findValue("retryable").asBoolean(), invalid.toString());
  }

  @Test
  void aRouteRefusalSaysWhichRouteWasMisused() {
    JsonNode wrongRoute = body(ValueConstraintLifecycle.routeRefusal(false, CedarResourceType.VALUE_CONSTRAINT, ID));
    assertTrue(wrongRoute.path("message").asText().startsWith("A value constraint is published only through its own"),
        wrongRoute.toString());

    JsonNode wrongType = body(ValueConstraintLifecycle.routeRefusal(true, CedarResourceType.FIELD, ID));
    assertTrue(wrongType.path("message").asText().startsWith("Only a value constraint is published through this route"),
        wrongType.toString());
    assertEquals(CedarResourceType.FIELD.getValue(), wrongType.findValue("resourceType").asText(), wrongType.toString());
  }

  @Test
  void anArtifactOfUnknownTypeIsRefusedOnTheValueConstraintRoute() {
    Response refusal = ValueConstraintLifecycle.routeRefusal(true, null, ID);
    assertNotNull(refusal);
    assertEquals(400, refusal.getStatus());
  }

  @Test
  void aGraphRepairMessageCitesARevisionOnlyWhenOneIsKnown() {
    for (String unknown : new String[]{null, "", "  "}) {
      String message = ValueConstraintLifecycle.graphRepairNeeded(ID, unknown);
      assertTrue(message.endsWith(ID + " needs repair."), message);
      assertFalse(message.contains("published revision"), message);
    }
  }

  private static JsonNode body(@Nullable Response response) {
    if (response == null) throw new AssertionError("Expected a refusal response");
    return JsonMapper.MAPPER.valueToTree(response.getEntity());
  }
}
