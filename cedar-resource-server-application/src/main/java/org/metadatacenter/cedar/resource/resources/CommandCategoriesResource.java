package org.metadatacenter.cedar.resource.resources;

import com.codahale.metrics.annotation.Timed;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarBackendException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerArtifactCurrentUserReport;
import org.metadatacenter.rest.assertion.noun.CedarInPlaceParameter;
import org.metadatacenter.rest.assertion.noun.CedarParameter;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.CategoryPermissionServiceSession;
import org.metadatacenter.server.CategoryHierarchyConflictException;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.VersionedCategoryPermissions;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.auth.CedarResourceBatchAttachCategoryRequest;
import org.metadatacenter.server.security.model.permission.category.CategoryCapability;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.List;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import static org.metadatacenter.rest.assertion.GenericAssertions.NonEmpty;

@Path("/command")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Command")
@SecurityRequirement(name = "api_key")
public class CommandCategoriesResource extends AbstractResourceServerResource {

  private static final Logger log = LoggerFactory.getLogger(CommandCategoriesResource.class);

  public CommandCategoriesResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @POST
  @Timed
  @Path("/detach-categories")
  @Operation(summary = "Detach multiple categories from an artifact", description = "Detach a list of existing categories from an existing artifact. The user must have the updateResource capability on the "
          + "artifact and the detachCategory capability on every category. Authorization and attachment are checked before any category is detached.",
      tags = {"Command", "Categories", "Category Operations"})
  @RequestBody(description = "Parameters of the detach operation", required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.CategoryAttachListRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The artifact's details, as they stood before the categories were detached",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactDetails"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response detachCategoriesFromArtifact() throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    c.must(c.request().getRequestBody()).be(NonEmpty);
    JsonNode categoryDetachmentRequest = c.request().getRequestBody().asJson();

    CedarResourceBatchAttachCategoryRequest categoryRequest;
    try {
      categoryRequest = JsonMapper.STRICT_MAPPER.treeToValue(categoryDetachmentRequest, CedarResourceBatchAttachCategoryRequest.class);
    } catch (JsonProcessingException e) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.MALFORMED_JSON_REQUEST_BODY)
          .message("Malformed batch category detachment request")
          .exception(e)
          .build();
    }

    String artifactId = linkedDataUtil.resolveResourceId(categoryRequest.getArtifactId());
    CedarParameter artifactIdParam = new CedarInPlaceParameter("artifactId", artifactId);
    c.must(artifactIdParam).be(NonEmpty);

    if (categoryRequest.getCategoryIds() == null || categoryRequest.getCategoryIds().isEmpty()) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .message("categoryIds must contain at least one category identifier")
          .build();
    }

    CedarUntypedArtifactId aid = CedarUntypedArtifactId.build(artifactId);

    userMustHaveCapabilityOnArtifact(c, aid, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.UPDATE_RESOURCE);

    FolderServerArtifactCurrentUserReport folderServerResource = getArtifactReport(c, aid);

    List<CedarCategoryId> categoryIds = new ArrayList<>();
    for (String categoryId : categoryRequest.getCategoryIds()) {
      CedarParameter categoryIdParam = new CedarInPlaceParameter("categoryId", categoryId);
      c.must(categoryIdParam).be(NonEmpty);
      CedarCategoryId ccid = CedarCategoryId.build(categoryId);
      userMustHaveCategoryCapability(c, ccid, CategoryCapability.DETACH_CATEGORY);
      categoryIds.add(ccid);
    }

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);
    List<CedarCategoryId> currentlyAttached = categorySession.getAttachedCategoryIds(aid);
    for (CedarCategoryId ccid : categoryIds) {
      if (!currentlyAttached.contains(ccid)) {
        return CedarResponse.notFound()
            .errorKey(CedarErrorKey.UNABLE_TO_DETACH_CATEGORY)
            .message("The category is not attached to the artifact")
            .parameter("categoryId", ccid.getId())
            .parameter("artifactId", artifactId)
            .build();
      }
    }

    boolean anyDetached = false;
    for (CedarCategoryId ccid : categoryIds) {
      if (categorySession.detachCategoryFromArtifact(ccid, aid)) {
        anyDetached = true;
      }
    }
    if (anyDetached) {
      FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
      FolderServerArtifact updatedResource = folderSession.findArtifactById(aid);
      updateIndexResource(updatedResource, c, true);
      return Response.ok().entity(folderServerResource).build();
    } else {
      return CedarResponse.notFound()
          .errorKey(CedarErrorKey.UNABLE_TO_DETACH_CATEGORY)
          .message("The category is not attached to the artifact")
          .parameter("categoryIds", categoryRequest.getCategoryIds())
          .parameter("artifactId", artifactId)
          .build();
    }
  }

  @POST
  @Timed
  @Path("/attach-categories")
  @Operation(summary = "Attach multiple categories to an artifact", description = "Attach a list of existing categories to an existing artifact. The user must have the updateResource capability on "
          + "the artifact and the attachCategory capability on every category. Authorization is completed before any category is attached.",
      tags = {"Command", "Categories", "Category Operations"})
  @RequestBody(description = "Parameters of the attach operation", required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.CategoryAttachListRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The artifact's details, as they stood before the categories were attached",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ArtifactDetails"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Category already attached or conflicts with an attached subcategory"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response attachCategoriesToArtifact() throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    c.must(c.request().getRequestBody()).be(NonEmpty);
    JsonNode categoryAttachmentRequest = c.request().getRequestBody().asJson();

    CedarResourceBatchAttachCategoryRequest categoryRequest = null;
    try {
      categoryRequest = JsonMapper.STRICT_MAPPER.treeToValue(categoryAttachmentRequest, CedarResourceBatchAttachCategoryRequest.class);
    } catch (JsonProcessingException e) {
      return CedarResponse.badRequest()
          .errorKey(CedarErrorKey.MALFORMED_JSON_REQUEST_BODY)
          .message("Malformed batch category attachment request")
          .exception(e)
          .build();
    }

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);

    String artifactId = linkedDataUtil.resolveResourceId(categoryRequest.getArtifactId());
    CedarParameter artifactIdParam = new CedarInPlaceParameter("artifactId", artifactId);
    c.must(artifactIdParam).be(NonEmpty);

    CedarUntypedArtifactId aid = CedarUntypedArtifactId.build(artifactId);

    userMustHaveCapabilityOnArtifact(c, aid, org.metadatacenter.server.security.model.permission.resource.ResourceCapability.UPDATE_RESOURCE);

    FolderServerArtifactCurrentUserReport folderServerResource = getArtifactReport(c, aid);

    // Validate the complete batch before changing the graph. Otherwise a category without attach
    // permission late in the list leaves every earlier category attached despite the 403 response.
    List<CedarCategoryId> categoryIds = new ArrayList<>();
    for (String categoryId : categoryRequest.getCategoryIds()) {
      CedarParameter categoryIdParam = new CedarInPlaceParameter("categoryId", categoryId);
      c.must(categoryIdParam).be(NonEmpty);
      CedarCategoryId ccid = CedarCategoryId.build(categoryId);
      FolderServerCategory category = categorySession.getCategoryById(ccid);
      if (category != null && category.getParentCategoryId() != null && !category.isAttachable()) {
        // Check that the user would at least have Classifier/detach authority before revealing
        // state, or return 400 when an authorized classifier/admin attempts to attach a grouping
        // or retired category.
        if (dataServices.getCategoryPermissionServiceSession(c)
            .userHasCapability(ccid, CategoryCapability.DETACH_CATEGORY)) {
          return CedarResponse.badRequest()
              .errorKey(CedarErrorKey.CATEGORY_NOT_ATTACHABLE)
              .message("Category \"" + category.getName() + "\" cannot be attached to artifacts")
              .parameter("categoryId", ccid.getId())
              .build();
        }
      }
      userMustHaveCategoryCapability(c, ccid, CategoryCapability.ATTACH_CATEGORY);
      categoryIds.add(ccid);
    }

    boolean changed;
    try {
      changed = categorySession.attachCategoriesToArtifact(categoryIds, aid);
    } catch (CategoryHierarchyConflictException e) {
      return switch (e.getReason()) {
        case NOT_ATTACHABLE -> CedarResponse.badRequest()
            .errorKey(CedarErrorKey.CATEGORY_NOT_ATTACHABLE)
            .message(e.getMessage())
            .parameter("categoryId", e.getCategoryId())
            .build();
        case DUPLICATE_IN_REQUEST, HIERARCHY_CONFLICT_IN_REQUEST -> CedarResponse.badRequest()
            .errorKey(CedarErrorKey.CATEGORY_HIERARCHY_CONFLICT)
            .message(e.getMessage())
            .parameter("categoryId", e.getCategoryId())
            .parameter("conflictingCategoryId", e.getConflictingCategoryId())
            .build();
        case ALREADY_ATTACHED, ANCESTOR_OF_ATTACHED -> CedarResponse.conflict()
            .errorKey(CedarErrorKey.CATEGORY_HIERARCHY_CONFLICT)
            .message(e.getMessage())
            .parameter("categoryId", e.getCategoryId())
            .parameter("conflictingCategoryId", e.getConflictingCategoryId())
            .build();
        case DETACH_PERMISSION_REQUIRED -> CedarResponse.forbidden()
            .errorKey(CedarErrorKey.NO_WRITE_ACCESS_TO_CATEGORY)
            .message(e.getMessage())
            .parameter("categoryId", e.getCategoryId())
            .build();
      };
    }
    if (changed) {
      FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
      FolderServerArtifact updatedResource = folderSession.findArtifactById(aid);
      updateIndexResource(updatedResource, c, true);
      return Response.ok().entity(folderServerResource).build();
    } else {
      return CedarResponse.internalServerError()
          .errorKey(CedarErrorKey.NO_CATEGORIES_WERE_ATTACHED)
          .message("No categories were attached")
          .parameter("categoryIds", categoryRequest.getCategoryIds())
          .parameter("artifactId", artifactId)
          .build();
    }
  }

}
