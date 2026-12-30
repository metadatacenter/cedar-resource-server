package org.metadatacenter.cedar.deltafinder;

import com.fasterxml.jackson.databind.JsonNode;
import org.metadatacenter.model.validation.CedarValidator;

/**
 * Counts the instances that are valid under a stored template and would be invalid under its replacement. An
 * instance that is already invalid loses nothing.
 */
public final class InstanceValidityComparison {

  private final JsonNode stored;
  private final JsonNode proposed;
  private long invalidated;
  private long unverified;

  public InstanceValidityComparison(JsonNode stored, JsonNode proposed) {
    this.stored = stored;
    this.proposed = proposed;
  }

  public void add(JsonNode instance) {
    try {
      if (valid(instance, stored) && !valid(instance, proposed)) {
        invalidated++;
      }
    } catch (Exception e) {
      // A validator that fails gives no verdict, and no verdict is not a pass.
      unverified++;
    }
  }

  /** Records instances that no verdict could be reached on. */
  public void addUnverified(long instances) {
    unverified += instances;
  }

  private static boolean valid(JsonNode instance, JsonNode template) throws Exception {
    return new CedarValidator().validateTemplateInstance(instance.deepCopy(), template.deepCopy()).canSave();
  }

  public long invalidated() {
    return invalidated;
  }

  public long unverified() {
    return unverified;
  }

  /** Whether every instance added is known to stay as valid as it was. */
  public boolean allUnaffected() {
    return invalidated == 0 && unverified == 0;
  }
}
