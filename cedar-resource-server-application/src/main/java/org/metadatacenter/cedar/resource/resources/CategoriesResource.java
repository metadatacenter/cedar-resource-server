package org.metadatacenter.cedar.resource.resources;

import jakarta.ws.rs.PATCH;
import static org.metadatacenter.rest.assertion.GenericAssertions.NonEmpty;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import java.util.ArrayList;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.POST;
import org.metadatacenter.server.security.model.auth.CedarResourceBatchAttachCategoryRequest;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.rest.assertion.noun.CedarInPlaceParameter;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerArtifactCurrentUserReport;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.constant.LinkedData;
import java.util.Locale;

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
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorPack;
import org.metadatacenter.error.CedarErrorReasonKey;
import org.metadatacenter.exception.CedarBackendException;
import org.metadatacenter.exception.CedarBadRequestException;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarObjectNotFoundException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.model.folderserver.basic.FolderServerCategory;
import org.metadatacenter.model.folderserver.currentuserpermissions.FolderServerCategoryCurrentUserReport;
import org.metadatacenter.model.folderserver.extract.FolderServerCategoryExtractWithChildren;
import org.metadatacenter.model.request.CategoryListRequest;
import org.metadatacenter.model.response.FolderServerCategoryListResponse;
import org.metadatacenter.operation.CedarOperations;
import org.metadatacenter.rest.assertion.noun.CedarParameter;
import org.metadatacenter.rest.assertion.noun.CedarRequestBody;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.CategoryPermissionServiceSession;
import org.metadatacenter.server.CategoryNotEmptyException;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.RevisionConflictException;
import org.metadatacenter.server.RevisionPrecondition;
import org.metadatacenter.server.SiblingNameConflictException;
import org.metadatacenter.server.VersionedCategoryPermissions;
import org.metadatacenter.server.VersionedResource;
import org.metadatacenter.server.cache.user.ProvenanceNameUtil;
import org.metadatacenter.server.neo4j.cypher.NodeProperty;
import org.metadatacenter.server.result.BackendCallResult;
import org.metadatacenter.server.security.model.permission.category.CategoryPermissionRequest;
import org.metadatacenter.server.security.model.permission.category.CategoryCapability;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.CedarUrlUtil;
import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.http.PagedQuery;
import org.metadatacenter.util.http.RevisionPreconditionParser;
import org.metadatacenter.util.json.JsonMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LIMIT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_OFFSET;
import static org.metadatacenter.id.CedarCategoryId.CATEGORY_ID_ROOT;
import static org.metadatacenter.rest.assertion.GenericAssertions.*;

@Path("/categories")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Categories")
@SecurityRequirement(name = "api_key")
public class CategoriesResource extends AbstractResourceServerResource {

  private static final Logger log = LoggerFactory.getLogger(CategoriesResource.class);

  public CategoriesResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @GET
  @Timed
  @Operation(summary = "Get all categories", description = "Get the list of all categories.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of categories",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryListResponse"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getAllCategories(
      @Parameter(description = "How many categories to return, from 1 to 500. Defaults to 100.",
          schema = @Schema(type = "integer", minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
      @Parameter(description = "How many categories to skip. Defaults to 0.",
          schema = @Schema(type = "integer", minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offsetParam) throws CedarException {

    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);

    PagedQuery pagedQuery = new PagedQuery(cedarConfig.getCategoryRESTAPI().getPagination())
        .limit(limitParam)
        .offset(offsetParam)
        .queryParameters(uriInfo.getQueryParameters());
    pagedQuery.validate();

    int limit = pagedQuery.getLimit();
    int offset = pagedQuery.getOffset();

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);
    FolderServerCategory root = categorySession.getRootCategory();
    c.should(root).be(NonNull).otherwiseNotFound(
        new CedarErrorPack().message("The root category can not be found!")
            .errorKey(CedarErrorKey.CATEGORY_NOT_FOUND));
    userMustHaveCategoryCapability(c, root.getResourceId(), CategoryCapability.READ_CATEGORY);

    List<FolderServerCategory> categories = categorySession.getAllCategories(limit, offset);
    long total = categorySession.getCategoryCount();

    FolderServerCategoryListResponse r = new FolderServerCategoryListResponse();

    CategoryListRequest req = new CategoryListRequest();
    req.setLimit(limit);
    req.setOffset(offset);

    r.setRequest(req);

    r.setCategories(categories);

    r.setTotalCount(total);
    r.setCurrentOffset(offset);

    UriBuilder builder = uriInfo.getAbsolutePathBuilder();
    URI absoluteURI = builder
        .build();

    r.setPaging(LinkHeaderUtil.getPagingLinkHeaders(absoluteURI.toString(), total, limit, offset));

    ProvenanceNameUtil.addProvenanceDisplayNames(r);

    return Response.ok().entity(r).build();
  }


  @POST
  @Timed
  @Operation(summary = "Create a category", description = "Create a category.")
  @RequestBody(description = "The category to be created", required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.CategoryCreateRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "201", description = "A category and what the current user may do with it",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryDetails")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A sibling category with the same name already exists"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response createCategory() throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);

    CedarRequestBody requestBody = c.request().getRequestBody()
        .mustHaveOnly(NodeProperty.NAME.getValue(), NodeProperty.DESCRIPTION.getValue(),
            NodeProperty.PARENT_CATEGORY_ID.getValue(), NodeProperty.IDENTIFIER.getValue(),
            NodeProperty.ATTACHABLE.getValue());

    requestBody.mustHaveStringValues("schema:name", "schema:description");
    CedarParameter categoryName = requestBody.get(NodeProperty.NAME.getValue());
    CedarParameter categoryDescription = requestBody.get(NodeProperty.DESCRIPTION.getValue());
    CedarParameter parentCategoryId = requestBody.get(NodeProperty.PARENT_CATEGORY_ID.getValue());
    CedarParameter identifier = requestBody.get(NodeProperty.IDENTIFIER.getValue());
    c.should(categoryName, categoryDescription, parentCategoryId).be(NonNull).otherwiseBadRequest();
    JsonNode createJson = requestBody.asJson();
    boolean attachable = true;
    if (createJson != null && createJson.has(NodeProperty.ATTACHABLE.getValue())) {
      JsonNode attachableNode = createJson.get(NodeProperty.ATTACHABLE.getValue());
      if (!attachableNode.isBoolean()) {
        return CedarResponse.badRequest()
            .message("attachable must be a boolean")
            .build();
      }
      attachable = attachableNode.asBoolean();
    }
    CedarCategoryId ccParentId = CedarCategoryId.build(presentValue(parentCategoryId));

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);

    FolderServerCategory parentCategory = categorySession.getCategoryById(ccParentId);
    c.should(parentCategory).be(NonNull).otherwiseBadRequest(
        new CedarErrorPack()
            .message("The parent category can not be found!")
            .parameter(NodeProperty.PARENT_CATEGORY_ID.getValue(), ccParentId)
            .operation(CedarOperations.lookup(FolderServerCategory.class, NodeProperty.ID.getValue(), ccParentId.getId()))
            .errorKey(CedarErrorKey.PARENT_CATEGORY_NOT_FOUND)
    );

    userMustHaveCategoryCapability(c, ccParentId, CategoryCapability.CREATE_CHILD_CATEGORY);

    FolderServerCategory newCategory;
    FolderServerCategory existingCategory = categorySession.getCategoryByParentAndName(ccParentId, categoryName.stringValue());
    if (existingCategory != null) {
      log.warn("There is a category with the same name (" + categoryName.stringValue()
          + ") under the parent category. Category names must be unique!");
      return siblingNameConflictResponse(categoryName.stringValue());
    } else {
      try {
        newCategory = categorySession.createCategory(ccParentId, categoryName.stringValue(), categoryDescription.stringValue(),
            identifier.stringValue(), attachable);
      } catch (SiblingNameConflictException e) {
        return siblingNameConflictResponse(categoryName.stringValue());
      }
      c.should(newCategory).be(NonNull).otherwiseInternalServerError(
          new CedarErrorPack()
              .message("There was an error while creating the category!")
              .operation(CedarOperations.create(FolderServerCategory.class, NodeProperty.NAME.getValue(), categoryName))
      );
    }

    FolderServerCategoryCurrentUserReport newCategoryReport = userMustHaveCategoryCapability(
        c, newCategory.getResourceId(), CategoryCapability.READ_CATEGORY);
    ProvenanceNameUtil.addProvenanceDisplayName(newCategoryReport);

    UriBuilder builder = uriInfo.getAbsolutePathBuilder();
    URI uri = builder.path(CedarUrlUtil.urlEncode(newCategory.getId())).build();
    return Response.created(uri).header(HttpHeaders.ETAG, RevisionPreconditionParser.format(1L))
        .entity(newCategoryReport).build();
  }

  @GET
  @Timed
  @Path("/root")
  @Operation(summary = "Get root category", description = "Get root category.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The root category and what the current user may do with it",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryDetails"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findRootCategory() throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);

    FolderServerCategory category = categorySession.getRootCategory();
    c.should(category).be(NonNull).otherwiseNotFound(
        new CedarErrorPack()
            .message("The root category can not be found!")
            .operation(CedarOperations.lookup(FolderServerCategory.class, "id", CATEGORY_ID_ROOT))
    );
    FolderServerCategoryCurrentUserReport report = userMustHaveCategoryCapability(
        c, category.getResourceId(), CategoryCapability.READ_CATEGORY);
    ProvenanceNameUtil.addProvenanceDisplayName(report);
    return Response.ok().entity(report).build();
  }

  @GET
  @Timed
  @Path("/{id}")
  @Operation(summary = "Get a category", description = "Get a category.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A category and what the current user may do with it",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryDetails")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findCategory(
      @Parameter(description = "Category UUID, categories/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.CATEGORY, id);

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);

    CedarCategoryId ccid = CedarCategoryId.build(id);

    VersionedResource<FolderServerCategory> snapshot = categorySession.getVersionedCategoryById(ccid);
    c.should(snapshot).be(NonNull).otherwiseNotFound(
        new CedarErrorPack()
            .message("The category can not be found by id!")
            .operation(CedarOperations.lookup(FolderServerCategory.class, "id", ccid.getId()))
    );

    FolderServerCategoryCurrentUserReport report = userMustHaveCategoryCapability(
        c, ccid, CategoryCapability.READ_CATEGORY);
    ProvenanceNameUtil.addProvenanceDisplayName(report);
    return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(snapshot.revision()))
        .entity(report).build();
  }

  @GET
  @Timed
  @Path("/tree")
  @Operation(summary = "Get category tree", description = "Get every category, nested under the root, with what the current user may do with each one.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The root category, with every category beneath it",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryTree"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findCategoryTree() throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);

    FolderServerCategory root = categorySession.getRootCategory();
    c.should(root).be(NonNull).otherwiseNotFound(
        new CedarErrorPack().message("The root category can not be found!")
            .errorKey(CedarErrorKey.CATEGORY_NOT_FOUND));
    userMustHaveCategoryCapability(c, root.getResourceId(), CategoryCapability.READ_CATEGORY);

    FolderServerCategoryExtractWithChildren category = categorySession.getCategoryTree();

    return Response.ok().entity(category).build();
  }

  @PUT
  @Timed
  @Path("/{id}")
  @Operation(summary = "Update a category", description = "Update a category.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "The category to be updated", required = true, content = @Content(schema = @Schema(implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.CategoryUpdateRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The updated category and what the current user may do with it",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryDetails")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A sibling category already has the requested name"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response updateCategory(
      @Parameter(description = "Category UUID, categories/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.CATEGORY, id);
    CedarCategoryId ccid = CedarCategoryId.build(id);

    CedarRequestBody requestBody = c.request().getRequestBody()
        .mustHaveOnly(NodeProperty.NAME.getValue(), NodeProperty.DESCRIPTION.getValue(),
            NodeProperty.IDENTIFIER.getValue(), NodeProperty.ATTACHABLE.getValue());

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);

    // A conditional update to a category that has gone fails its precondition, since what the caller
    // read has gone. An unconditional one is a write to nothing, and was answered 412 as well.
    String ifMatch = c.getIfMatchHeader();
    FolderServerCategory existingCategory = categorySession.getCategoryById(ccid);
    if (existingCategory == null) {
      if (!RevisionPreconditionParser.isAbsent(ifMatch)) {
        return categoryUpdateTargetDeleted();
      }
      c.should(existingCategory).be(NonNull).otherwiseNotFound(
          new CedarErrorPack()
              .message("The category can not be found by id!")
              .operation(CedarOperations.lookup(FolderServerCategory.class, "id", ccid.getId()))
      );
    }

    userMustHaveCategoryCapability(c, ccid, CategoryCapability.UPDATE_CATEGORY);

    if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
      return CedarResponse.preconditionRequired()
          .message("Updating a category requires the ETag returned by GET in If-Match")
          .build();
    }
    RevisionPrecondition precondition = RevisionPreconditionParser.parse(ifMatch);

    requestBody.mustHaveStringValues("schema:name", "schema:description");
    CedarParameter categoryName = requestBody.get(NodeProperty.NAME.getValue());
    CedarParameter categoryDescription = requestBody.get(NodeProperty.DESCRIPTION.getValue());
    CedarParameter categoryIdentifier = requestBody.get(NodeProperty.IDENTIFIER.getValue());
    c.should(categoryName, categoryDescription).be(NonNull).otherwiseBadRequest();

    // The root category has no parent, and no category is stored under a missing parent.
    String parentId = existingCategory.getParentCategoryId();
    FolderServerCategory sameNameCategory = parentId == null ? null
        : categorySession.getCategoryByParentAndName(CedarCategoryId.build(parentId), categoryName.stringValue());

    if (sameNameCategory != null && !sameNameCategory.getId().equals(ccid.getId())) {
      return CedarResponse.conflict()
          .errorKey(CedarErrorKey.CATEGORY_ALREADY_PRESENT)
          .message("There is already a category with the same name under the parent category")
          .parameter("name", categoryName.stringValue())
          .parameter("conflictingCategoryId", sameNameCategory.getId())
          .build();
    }

    JsonNode putJson = requestBody.asJson();
    Boolean putAttachable = null;
    if (putJson != null && putJson.has(NodeProperty.ATTACHABLE.getValue())) {
      JsonNode attachableNode = putJson.get(NodeProperty.ATTACHABLE.getValue());
      if (!attachableNode.isBoolean()) {
        return CedarResponse.badRequest()
            .message("attachable must be a boolean")
            .build();
      }
      putAttachable = attachableNode.asBoolean();
    }

    Map<NodeProperty, Object> updateFields = new HashMap<>();
    String name = presentValue(categoryName);
    updateFields.put(NodeProperty.NAME, name);
    updateFields.put(NodeProperty.NAME_LOWER, name.toLowerCase(Locale.ROOT));
    updateFields.put(NodeProperty.DESCRIPTION, categoryDescription.stringValue());
    updateFields.put(NodeProperty.IDENTIFIER, categoryIdentifier.stringValue());
    if (putAttachable != null) {
      updateFields.put(NodeProperty.ATTACHABLE, putAttachable);
    }
    VersionedResource<FolderServerCategory> updatedCategory;
    try {
      updatedCategory = categorySession.updateCategoryById(ccid, updateFields, precondition);
    } catch (SiblingNameConflictException e) {
      return siblingNameConflictResponse(categoryName.stringValue());
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .message("The category has been updated since it was read")
          .build();
    }

    if (updatedCategory == null) {
      return categoryUpdateTargetDeleted();
    }

    FolderServerCategoryCurrentUserReport updatedCategoryReport = userMustHaveCategoryCapability(
        c, ccid, CategoryCapability.UPDATE_CATEGORY);
    ProvenanceNameUtil.addProvenanceDisplayName(updatedCategoryReport);

    return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(updatedCategory.revision()))
        .entity(updatedCategoryReport).build();
  }

  private static Response categoryUpdateTargetDeleted() {
    return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
        .message("The category no longer exists, so the conditional update can not be applied")
        .build();
  }

  @PATCH
  @Timed
  @Path("/{id}")
  @Consumes(org.metadatacenter.constant.HttpConstants.CONTENT_TYPE_APPLICATION_MERGE_PATCH_JSON)
  @Operation(summary = "Partially update a category",
      description = "Set one or more of schema:name, schema:description, schema:identifier and attachable on a category. "
          + "Send the ETag returned by GET /categories/{id} in If-Match.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "The category properties to change", required = true,
      content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryPatchRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The updated category and what the current user may do with it",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryDetails")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "A sibling category already has the requested name"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response patchCategory(
      @Parameter(description = "Category UUID, categories/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.CATEGORY, id);
    CedarCategoryId ccid = CedarCategoryId.build(id);

    CedarRequestBody requestBody = c.request().getRequestBody()
        .mustHaveOnly(NodeProperty.NAME.getValue(), NodeProperty.DESCRIPTION.getValue(),
            NodeProperty.IDENTIFIER.getValue(), NodeProperty.ATTACHABLE.getValue());
    JsonNode patch = requestBody.asJson();
    if (patch == null || !patch.isObject() || patch.isEmpty()) {
      return CedarResponse.badRequest()
          .message("Provide at least one of schema:name, schema:description, schema:identifier or attachable")
          .build();
    }
    if (patch.has(NodeProperty.NAME.getValue())
        && (!patch.get(NodeProperty.NAME.getValue()).isTextual()
            || patch.get(NodeProperty.NAME.getValue()).asText().isBlank())) {
      return CedarResponse.badRequest()
          .message("schema:name must be a nonempty string")
          .build();
    }
    if (patch.has(NodeProperty.DESCRIPTION.getValue())
        && !patch.get(NodeProperty.DESCRIPTION.getValue()).isTextual()
        && !patch.get(NodeProperty.DESCRIPTION.getValue()).isNull()) {
      return CedarResponse.badRequest()
          .message("schema:description must be a string or null")
          .build();
    }
    if (patch.has(NodeProperty.IDENTIFIER.getValue())
        && !patch.get(NodeProperty.IDENTIFIER.getValue()).isTextual()
        && !patch.get(NodeProperty.IDENTIFIER.getValue()).isNull()) {
      return CedarResponse.badRequest()
          .message("schema:identifier must be a string or null")
          .build();
    }
    if (patch.has(NodeProperty.ATTACHABLE.getValue())
        && !patch.get(NodeProperty.ATTACHABLE.getValue()).isBoolean()) {
      return CedarResponse.badRequest()
          .message("attachable must be a boolean")
          .build();
    }

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);
    String ifMatch = c.getIfMatchHeader();
    FolderServerCategory existingCategory = categorySession.getCategoryById(ccid);
    if (existingCategory == null) {
      if (!RevisionPreconditionParser.isAbsent(ifMatch)) {
        return categoryUpdateTargetDeleted();
      }
      c.should(existingCategory).be(NonNull).otherwiseNotFound(
          new CedarErrorPack()
              .message("The category can not be found by id!")
              .operation(CedarOperations.lookup(FolderServerCategory.class, "id", ccid.getId()))
      );
    }

    userMustHaveCategoryCapability(c, ccid, CategoryCapability.UPDATE_CATEGORY);

    if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
      return CedarResponse.preconditionRequired()
          .message("Updating a category requires the ETag returned by GET in If-Match")
          .build();
    }
    RevisionPrecondition precondition = RevisionPreconditionParser.parse(ifMatch);

    Map<NodeProperty, Object> updateFields = new HashMap<>();
    String newName = null;
    if (patch.has(NodeProperty.NAME.getValue())) {
      newName = patch.get(NodeProperty.NAME.getValue()).asText();
      // The root category has no parent, and no category is stored under a missing parent.
      String parentId = existingCategory.getParentCategoryId();
      FolderServerCategory sameNameCategory = parentId == null ? null
          : categorySession.getCategoryByParentAndName(CedarCategoryId.build(parentId), newName);
      if (sameNameCategory != null && !sameNameCategory.getId().equals(ccid.getId())) {
        return CedarResponse.conflict()
            .errorKey(CedarErrorKey.CATEGORY_ALREADY_PRESENT)
            .message("There is already a category with the same name under the parent category")
            .parameter("name", newName)
            .parameter("conflictingCategoryId", sameNameCategory.getId())
            .build();
      }
      updateFields.put(NodeProperty.NAME, newName);
      updateFields.put(NodeProperty.NAME_LOWER, newName.toLowerCase(Locale.ROOT));
    }
    if (patch.has(NodeProperty.DESCRIPTION.getValue())) {
      JsonNode desc = patch.get(NodeProperty.DESCRIPTION.getValue());
      updateFields.put(NodeProperty.DESCRIPTION, desc.isNull() ? "" : desc.asText());
    }
    if (patch.has(NodeProperty.IDENTIFIER.getValue())) {
      JsonNode ident = patch.get(NodeProperty.IDENTIFIER.getValue());
      updateFields.put(NodeProperty.IDENTIFIER, ident.isNull() ? null : ident.asText());
    }
    if (patch.has(NodeProperty.ATTACHABLE.getValue())) {
      updateFields.put(NodeProperty.ATTACHABLE, patch.get(NodeProperty.ATTACHABLE.getValue()).asBoolean());
    }

    VersionedResource<FolderServerCategory> updatedCategory;
    try {
      updatedCategory = categorySession.updateCategoryById(ccid, updateFields, precondition);
    } catch (SiblingNameConflictException e) {
      return siblingNameConflictResponse(newName != null ? newName : existingCategory.getName());
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .message("The category has been updated since it was read")
          .build();
    }
    if (updatedCategory == null) {
      return categoryUpdateTargetDeleted();
    }

    FolderServerCategoryCurrentUserReport updatedCategoryReport = userMustHaveCategoryCapability(
        c, ccid, CategoryCapability.UPDATE_CATEGORY);
    ProvenanceNameUtil.addProvenanceDisplayName(updatedCategoryReport);

    return Response.ok().header(HttpHeaders.ETAG, RevisionPreconditionParser.format(updatedCategory.revision()))
        .entity(updatedCategoryReport).build();
  }

  @DELETE
  @Timed
  @Path("/{id}")
  @Operation(summary = "Delete a category", description = "Delete a category.",
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @ApiResponses({
      @ApiResponse(responseCode = "204", description = "Successful operation (no content)"),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "409", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Category still has children or attached artifacts"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response deleteCategory(
      @Parameter(description = "Category UUID, categories/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();

    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.CATEGORY, id);
    CedarCategoryId ccid = CedarCategoryId.build(id);

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);
    FolderServerCategory existingCategory = categorySession.getCategoryById(ccid);

    c.should(existingCategory).be(NonNull).otherwiseNotFound(
        new CedarErrorPack()
            .message("The category can not be found by id!")
            .operation(CedarOperations.lookup(FolderServerCategory.class, "id", ccid.getId()))
    );

    FolderServerCategory categoryWritable = userMustHaveCategoryCapability(
        c, ccid, CategoryCapability.DELETE_CATEGORY);

    if (categoryWritable.getParentCategoryId() == null) {
      CedarErrorPack cedarErrorPack = new CedarErrorPack();
      cedarErrorPack.status(CedarResponseStatus.BAD_REQUEST)
          .message("The root category can not be deleted!")
          .parameter(NodeProperty.ID.getValue(), ccid.getId())
          .operation(CedarOperations.delete(FolderServerCategory.class, NodeProperty.ID.getValue(), ccid.getId()))
          .errorKey(CedarErrorKey.ROOT_CATEGORY_CAN_NOT_BE_DELETED);
      throw new CedarBadRequestException(cedarErrorPack);
    }

    String ifMatch = c.getIfMatchHeader();
    if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
      return CedarResponse.preconditionRequired()
          .message("Deleting a category requires the ETag returned by GET in If-Match")
          .build();
    }
    boolean deleted;
    try {
      deleted = categorySession.deleteCategoryById(ccid, RevisionPreconditionParser.parse(ifMatch));
    } catch (CategoryNotEmptyException e) {
      return CedarResponse.conflict()
          .id(id)
          .errorKey(CedarErrorKey.CATEGORY_CAN_NOT_BE_DELETED)
          .errorReasonKey(CedarErrorReasonKey.NON_EMPTY_CATEGORY)
          .parameter("childCategoryCount", e.getChildCategoryCount())
          .parameter("artifactCount", e.getArtifactCount())
          .message("Categories with children or attached artifacts can not be deleted")
          .build();
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .message("The category has been updated since it was read")
          .build();
    }
    if (!deleted) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .message("The category was deleted before this deletion could be applied")
          .build();
    }

    // TODO: if there will be a search index for this, handle that as well. Throughout the whole process.

    return Response.noContent().build();
  }

  @GET
  @Timed
  @Path("/{id}/permissions")
  @Operation(summary = "Get category permissions",
      description = "Get the category owner, direct user grants and direct group grants. Any user with the readCategory capability may read this response.",
      tags = {"Categories", "Permissions"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Category permissions",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryPermissions")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response getCategoryPermissions(
      @Parameter(description = "Category UUID, categories/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.CATEGORY, id);

    CategoryPermissionServiceSession categoryPermissionSession =
        dataServices.getCategoryPermissionServiceSession(c);

    CedarCategoryId categoryId = CedarCategoryId.build(id);
    userMustHaveCategoryCapability(c, categoryId, CategoryCapability.READ_CATEGORY);

    VersionedCategoryPermissions permissions =
        categoryPermissionSession.getVersionedCategoryPermissions(categoryId);
    return Response.ok()
        .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(permissions.revision()))
        .entity(permissions.content()).build();

  }

  @PUT
  @Timed
  @Path("/{id}/permissions")
  @Operation(summary = "Replace category grants",
      description = "Atomically replace the direct user and group role grants. This operation does not change ownership or inherited roles. The caller must have the manageGrants capability.",
      tags = {"Categories", "Permissions"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "Complete replacement for the category's direct grants.", required = true,
      content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryAclUpdateRequest")))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Updated category permissions",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryPermissions")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "415", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unsupported media type"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response updateCategoryPermissions(
      @Parameter(description = "Category UUID, categories/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.CATEGORY, id);

    c.must(c.request().getRequestBody()).be(NonEmpty);
    JsonNode permissionUpdateRequest = c.request().getRequestBody().asJson();

    CedarCategoryId categoryId = CedarCategoryId.build(id);
    userMustHaveCategoryCapability(c, categoryId, CategoryCapability.MANAGE_GRANTS);

    CategoryPermissionServiceSession categoryPermissionSession =
        dataServices.getCategoryPermissionServiceSession(c);

    CategoryPermissionRequest permissionsRequest = null;
    try {
      permissionsRequest = JsonMapper.STRICT_MAPPER.treeToValue(permissionUpdateRequest, CategoryPermissionRequest.class);
    } catch (JsonProcessingException e) {
      log.error("Error while reading permission update request", e);
      return CedarResponse.badRequest()
          .message("Error while reading permission update request!")
          .errorKey(CedarErrorKey.MALFORMED_JSON_REQUEST_BODY)
          .exception(e)
          .build();
    }

    String ifMatch = c.getIfMatchHeader();
    if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
      return CedarResponse.preconditionRequired()
          .id(categoryId)
          .message("Replacing category permissions requires the ETag returned by GET in If-Match")
          .build();
    }

    BackendCallResult<VersionedCategoryPermissions> backendCallResult;
    try {
      backendCallResult = categoryPermissionSession.updateCategoryPermissions(categoryId,
          permissionsRequest, RevisionPreconditionParser.parse(ifMatch));
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .id(categoryId)
          .message("The category permissions have been updated since they were read")
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .build();
    }
    if (backendCallResult.isError()) {
      throw new CedarBackendException(backendCallResult);
    }

    VersionedCategoryPermissions permissions = payloadOf(backendCallResult);
    return Response.ok()
        .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(permissions.revision()))
        .entity(permissions.content()).build();
  }

  @PATCH
  @Timed
  @Path("/{id}/permissions")
  @Operation(summary = "Transfer category ownership",
      description = "Replace the owner of a category with another user. Only the current owner may perform this operation. "
          + "Send the ETag returned by the category permissions endpoint in If-Match.",
      tags = {"Command", "Categories", "Permissions"},
      parameters = @Parameter(ref = "#/components/parameters/IfMatch"))
  @RequestBody(description = "The category and new owner.", required = true,
      content = @Content(schema = @Schema(
          implementation = org.metadatacenter.cedar.resource.resources.swaggermodel.TransferOwnershipRequest.class)))
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "Ownership transferred",
          content = @Content(schema = @Schema(ref = "#/components/schemas/CategoryPermissions")),
          headers = @Header(name = "ETag", ref = "#/components/headers/ETag")),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "412", ref = "#/components/responses/PreconditionFailed"),
      @ApiResponse(responseCode = "428", ref = "#/components/responses/PreconditionRequired")
  })
  @Consumes(MediaType.APPLICATION_JSON)
  public Response transferCategoryOwnership(
      @Parameter(description = "Category UUID, categories/UUID selector, or full stored IRI encoded as one path segment.", required = true)
      @PathParam(PP_ID) String id) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(CedarResourceType.CATEGORY, id);
    c.request().getRequestBody().mustHaveOnly("newOwnerId");
    CedarParameter newOwnerIdParam = c.request().getRequestBody().get("newOwnerId");
    c.must(newOwnerIdParam).be(NonEmpty);

    CedarCategoryId categoryId = CedarCategoryId.build(id);
    userMustHaveCategoryCapability(c, categoryId, CategoryCapability.TRANSFER_OWNERSHIP);

    String ifMatch = c.getIfMatchHeader();
    if (ifMatch == null || RevisionPreconditionParser.isAbsent(ifMatch)) {
      return CedarResponse.preconditionRequired()
          .id(categoryId)
          .message("Transferring category ownership requires the permissions ETag in If-Match")
          .build();
    }

    CategoryPermissionServiceSession permissions = dataServices.getCategoryPermissionServiceSession(c);
    BackendCallResult<VersionedCategoryPermissions> result;
    try {
      result = permissions.transferCategoryOwnership(categoryId,
          CedarUserId.build(presentValue(newOwnerIdParam)), RevisionPreconditionParser.parse(ifMatch));
    } catch (RevisionConflictException e) {
      return CedarResponse.status(CedarResponseStatus.PRECONDITION_FAILED)
          .id(categoryId)
          .message("The category permissions have changed since they were read")
          .parameter("currentETag", RevisionPreconditionParser.format(e.getCurrentRevision()))
          .build();
    }
    if (result.isError()) {
      throw new CedarBackendException(result);
    }

    VersionedCategoryPermissions transferred = payloadOf(result);
    return Response.ok(transferred.content())
        .header(HttpHeaders.ETAG, RevisionPreconditionParser.format(transferred.revision()))
        .build();
  }
}
