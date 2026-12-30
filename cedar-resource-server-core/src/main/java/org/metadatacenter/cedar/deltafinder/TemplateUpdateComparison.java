package org.metadatacenter.cedar.deltafinder;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.artifacts.model.core.TemplateSchemaArtifact;
import org.metadatacenter.artifacts.model.reader.JsonArtifactReader;

/**
 * What saving one template document over another would change for the instances of the template.
 *
 * <p>Two comparisons are needed. {@link DeltaFinder} compares the templates the documents describe, and reports
 * what an author changed. The stored schema is compared as JSON, since a save can also rewrite an older JSON
 * Schema shape into the current one while the template it describes stays the same.
 *
 * @param destructiveChanges    changes to the described template that a stored instance can fail
 * @param nonDestructiveChanges the other changes to the described template
 * @param storedSchemaChanges   whether the JSON Schema that instances are validated against would change
 */
public record TemplateUpdateComparison(int destructiveChanges, int nonDestructiveChanges,
                                       boolean storedSchemaChanges) {

  /** Compares a stored template, already read, with the document that would replace it. */
  public static TemplateUpdateComparison of(TemplateSchemaArtifact storedTemplate, ObjectNode stored,
                                            ObjectNode proposed) {
    TemplateSchemaArtifact proposedTemplate =
        JsonArtifactReader.forAuthoring().readTemplateSchemaArtifact(proposed.deepCopy());
    Delta delta = new DeltaFinder().findDelta(storedTemplate, proposedTemplate);
    return new TemplateUpdateComparison(delta.getDestructiveChanges().size(), delta.getNonDestructiveChanges().size(),
        !TemplateValidationSchema.sameValidation(stored, proposed));
  }

  /**
   * Whether two documents define the same template as written, for a document the artifact library cannot read.
   * Only what a save assigns, such as identifiers and provenance, is left out of the comparison.
   */
  public static boolean sameDefinition(ObjectNode stored, ObjectNode proposed) {
    return TemplateValidationSchema.sameDefinition(stored, proposed);
  }

  /** Whether the described template changes, additively or otherwise. */
  public boolean templateChanges() {
    return destructiveChanges > 0 || nonDestructiveChanges > 0;
  }

  /** Whether nothing the instances depend on changes. */
  public boolean unchanged() {
    return !templateChanges() && !storedSchemaChanges;
  }
}
