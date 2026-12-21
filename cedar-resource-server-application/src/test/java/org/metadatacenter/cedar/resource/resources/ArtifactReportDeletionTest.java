package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import org.junit.jupiter.api.Test;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarPermissionException;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.util.json.JsonMapper;
import org.neo4j.driver.exceptions.ClientException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class ArtifactReportDeletionTest {
  private final CedarTemplateId id = CedarTemplateId.build(
      "https://repo.metadatacenter.org/templates/10000000-0000-4000-8000-000000000004");
  private final CedarRequestContext context = mock(CedarRequestContext.class);
  private final FolderServiceSession folders = mock(FolderServiceSession.class);
  private final ResourcePermissionServiceSession permissions = mock(ResourcePermissionServiceSession.class);
  private final FolderServerArtifact artifact = mock(FolderServerArtifact.class);
  private final CedarDataServices services = mock(CedarDataServices.class);
  private final AbstractResourceServerResource resource =
      new AbstractResourceServerResource(mock(CedarConfig.class), services) {};

  ArtifactReportDeletionTest() {
    when(services.getFolderServiceSession(context)).thenReturn(folders);
    when(services.getResourcePermissionServiceSession(context)).thenReturn(permissions);
    when(permissions.userHasCapability(id, ResourceCapability.READ_RESOURCE)).thenReturn(true);
    when(folders.findArtifactById(id)).thenReturn(artifact).thenReturn(null);
  }

  @Test
  void deletionWhileStreamingThePathIsANormalMissingArtifact() throws Exception {
    when(folders.findNodePathExtract(artifact)).thenThrow(new RuntimeException("query", missingNode()));
    assertEquals(404, resource.generateArtifactReportResponse(context, id).getStatus());
    verify(folders, times(2)).findArtifactById(id);
  }

  @Test
  void aMissingAncestorDoesNotHideAQueryFailure() {
    when(folders.findArtifactById(id)).thenReturn(artifact);
    var failure = missingNode();
    when(folders.findNodePathExtract(artifact)).thenThrow(failure);
    assertSame(failure, assertThrows(ClientException.class, () -> resource.generateArtifactReportResponse(context, id)));
  }

  @Test
  void anUnrelatedGraphFailureIsNeverTranslated() {
    var failure = new ClientException("Neo.ClientError.Statement.SyntaxError", "bad query");
    when(folders.findNodePathExtract(artifact)).thenThrow(failure);
    assertSame(failure, assertThrows(ClientException.class, () -> resource.generateArtifactReportResponse(context, id)));
    verify(folders).findArtifactById(id);
  }

  @Test
  void deletionBetweenExistenceAndPermissionReadsIsANormalMissingArtifact() throws Exception {
    when(permissions.userHasCapability(id, ResourceCapability.READ_RESOURCE)).thenReturn(false);
    assertEquals(404, resource.generateArtifactReportResponse(context, id).getStatus());
    verify(folders, never()).findNodePathExtract(artifact);
  }

  @Test
  void deletionBeforeReadingAccessFactsDoesNotReturnAStaleReport() throws Exception {
    when(artifact.getResourceId()).thenReturn(id);
    assertEquals(404, resource.generateArtifactReportResponse(context, id).getStatus());
  }

  @Test
  void deniedReadsNeverReachThePath() {
    when(folders.findArtifactById(id)).thenReturn(artifact);
    when(permissions.userHasCapability(id, ResourceCapability.READ_RESOURCE)).thenReturn(false);
    assertThrows(CedarPermissionException.class, () -> resource.generateArtifactReportResponse(context, id));
    verify(folders, never()).findNodePathExtract(artifact);
  }

  @Test
  void aNodeThatLosesItsTypeDuringAReportIsMissingOnlyAfterASecondReadConfirmsDeletion() throws Exception {
    var failure = invalidType("{}");
    when(folders.findNodePathExtract(artifact)).thenThrow(failure);
    assertEquals(404, resource.generateArtifactReportResponse(context, id).getStatus());
    verify(folders, times(2)).findArtifactById(id);
  }

  @Test
  void anExistingNodeWithoutATypeIsStillAnError() {
    var failure = invalidType("{}");
    when(folders.findArtifactById(id)).thenReturn(artifact);
    when(folders.findNodePathExtract(artifact)).thenThrow(failure);
    assertSame(failure, assertThrows(IllegalStateException.class, () -> resource.generateArtifactReportResponse(context, id)));
  }

  @Test
  void anUnknownResourceTypeIsNeverTakenForDeletion() {
    var failure = invalidType("{\"resourceType\":\"future-kind\"}");
    when(folders.findNodePathExtract(artifact)).thenThrow(failure);
    assertSame(failure, assertThrows(IllegalStateException.class, () -> resource.generateArtifactReportResponse(context, id)));
    verify(folders).findArtifactById(id);
  }

  private static IllegalStateException invalidType(String document) {
    var cause = assertThrows(InvalidTypeIdException.class,
        () -> JsonMapper.TOLERANT_MAPPER.readValue(document, FolderServerArtifact.class));
    return new IllegalStateException("unreadable graph resource", cause);
  }

  private static ClientException missingNode() {
    return new ClientException("Neo.ClientError.Statement.EntityNotFound", "Node 42 was unexpectedly deleted");
  }
}
