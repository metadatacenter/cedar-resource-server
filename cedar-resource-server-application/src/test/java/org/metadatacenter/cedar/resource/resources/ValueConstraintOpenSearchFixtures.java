package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.model.BiboStatus;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.GraphDbObjectBuilder;
import org.metadatacenter.model.ResourceVersion;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerSchemaArtifact;
import org.metadatacenter.util.artifact.ArtifactYamlTranscoder;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.util.Map;

/**
 * Shared fixture builders for the OpenSearch integration tests covering first-class value
 * constraints ({@link IndexedSearchOpenSearchIT} and {@link ResourceStateRoundTripIT}).
 */
final class ValueConstraintOpenSearchFixtures {

  private ValueConstraintOpenSearchFixtures() {
  }

  @FunctionalInterface
  interface ThrowingSupplier<T> {
    T get() throws Exception;
  }

  @FunctionalInterface
  interface ThrowingRunnable {
    void run() throws Exception;
  }

  /**
   * Minimal text value-constraint JSON document built through the real YAML-to-JSON transcoder,
   * with no terminology dependencies so strict publication can run without a terminology server.
   */
  static ObjectNode minimalTextValueConstraintJson(String name) {
    try {
      String json = ArtifactYamlTranscoder.yamlToJsonString("""
          type: value-constraint
          name: Specimen identifier
          description: Study specimen codes begin with SP-.
          datatype: xsd:string
          minLength: 6
          maxLength: 16
          regex: '^SP-[A-Z0-9]+$'
          """, CedarResourceType.VALUE_CONSTRAINT);
      ObjectNode document = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(json);
      return document.put("schema:name", name);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * Builds a workspace-graph value-constraint node matching what resource creation registers in
   * Neo4j, ready for {@code FolderServiceSession.createResourceAsChildOfId}.
   */
  static FolderServerArtifact newGraphValueConstraint(String cedarId, String name, String version, BiboStatus status) {
    FolderServerArtifact artifact = GraphDbObjectBuilder.forResourceType(
        CedarResourceType.VALUE_CONSTRAINT,
        CedarValueConstraintId.build(cedarId),
        name,
        null,
        null,
        ResourceVersion.forValue(version),
        status);
    if (artifact instanceof FolderServerSchemaArtifact schemaArtifact) {
      schemaArtifact.setLatestVersion(true);
      schemaArtifact.setLatestDraftVersion(status == BiboStatus.DRAFT);
      schemaArtifact.setLatestPublishedVersion(status == BiboStatus.PUBLISHED);
    }
    return artifact;
  }

  static void setDefinitionWrites(CedarConfig cedarConfig, boolean enabled) {
    var flags = cedarConfig.getValueConstraintFeatures();
    try {
      JsonMapper.MAPPER.updateValue(flags, Map.of("definitionWrites", enabled));
    } catch (IOException ex) {
      throw new AssertionError(ex);
    }
  }

  /** Runs an action with {@code definitionWrites} enabled and always restores the previous flag. */
  static <T> T withDefinitionWrites(CedarConfig cedarConfig, ThrowingSupplier<T> action) throws Exception {
    boolean previous = cedarConfig.getValueConstraintFeatures().isDefinitionWrites();
    setDefinitionWrites(cedarConfig, true);
    try {
      return action.get();
    } finally {
      setDefinitionWrites(cedarConfig, previous);
    }
  }

  /** Runs an action with {@code definitionWrites} enabled and always restores the previous flag. */
  static void withDefinitionWrites(CedarConfig cedarConfig, ThrowingRunnable action) throws Exception {
    withDefinitionWrites(cedarConfig, () -> {
      action.run();
      return null;
    });
  }
}
