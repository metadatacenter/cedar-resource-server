package org.metadatacenter.cedar.resource.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.bridge.PathInfoBuilder;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarArtifactId;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.request.NodeListQueryType;
import org.metadatacenter.model.request.NodeListRequest;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.model.response.FolderServerNodeMapListResponse;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.GraphReadPhaseEvent;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.cache.user.ProvenanceNameUtil;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;
import org.metadatacenter.util.NodeListUtil;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.http.PagedSortedTypedQuery;
import org.metadatacenter.util.http.ModifiedDateQuery;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import java.net.URI;
import java.util.*;
import java.util.stream.Stream;

import static org.metadatacenter.constant.CedarPathParameters.PP_ID;
import static org.metadatacenter.constant.CedarQueryParameters.*;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;
import org.jspecify.annotations.Nullable;

@Path("/folders")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Folder Contents")
@SecurityRequirement(name = "api_key")
public class FolderContentsResource extends AbstractResourceServerResource {

  public FolderContentsResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @GET
  @Timed
  @Path("/{id}/contents")
  @Operation(summary = "Get the contents of a folder", description = "Get the contents of a folder.", tags = {"Folders", "Folder Contents", "Versioning"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A page of resources in the folder",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ResourceListResponse"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findFolderContentsById(
      @Parameter(description = "Folder identifier. Example: https://repo.metadatacenter.org/folders/"
          + "8bc64ab5-df6b-48c8-8c61-6c016245918e", required = true)
      @PathParam(PP_ID) String id,
      @Parameter(description = "Resource types as comma separated values. The allowed values are: 'folder', 'field', "
          + "'element', 'template', 'instance', 'value-constraint'")
      @QueryParam(QP_RESOURCE_TYPES) Optional<String> resourceTypes,
      @Parameter(description = "Version selector. It is only handled for template-fields, template-elements, value constraints and templates. "
          + "The allowed values are: 'latest', 'latest-by-status', 'all'",
          schema = @Schema(type = "string", allowableValues = {"latest", "latest-by-status", "all"}))
      @QueryParam(QP_VERSION) Optional<String> versionParam,
      @Parameter(description = "Publication status selector. It is only handled for template-fields, template-elements, value constraints and "
          + "templates. The allowed values are: 'bibo:draft', 'bibo:published', 'all'",
          schema = @Schema(type = "string", allowableValues = {"bibo:draft", "bibo:published", "all"}))
      @QueryParam(QP_PUBLICATION_STATUS) Optional<String> publicationStatusParam,
      @Parameter(description = "Sort field names as comma separated values. Prepending a field with '-' means descending "
          + "order on that field. The allowed values are: 'name', 'lastUpdatedOnTS', 'createdOnTS', 'foldersFirst'. "
          + "Prepend 'foldersFirst,' to group folders before artifacts, followed by the desired field and direction.")
      @QueryParam(QP_SORT) Optional<String> sortParam,
      @Parameter(description = "How many resources to return, from 1 to 500. Defaults to 100.",
          schema = @Schema(type = "integer", minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
      @Parameter(description = "How many resources to skip. Defaults to 0.",
          schema = @Schema(type = "integer", minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offsetParam,
      @Parameter(description = ModifiedDateQuery.AFTER_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_MODIFIED_AFTER) List<String> modifiedAfterParam,
      @Parameter(description = ModifiedDateQuery.BEFORE_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_MODIFIED_BEFORE) List<String> modifiedBeforeParam,
      @Parameter(description = "Category identifier. Only the artifacts in the category, or in any category beneath it, "
          + "are returned. Folders have no category. A value that is not an http or https address is refused with a 400.",
          schema = @Schema(type = "string", format = "uri"))
      @QueryParam(QP_CATEGORY_ID) Optional<String> categoryIdParam) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);

    if (id != null) {
      id = id.trim();
    }

    if (id == null || id.length() == 0) {
      throw new CedarProcessingException("You need to specify id as a request parameter!");
    }

    CedarFolderId fid = CedarFolderId.build(id);

    PagedSortedTypedQuery pagedSortedTypedQuery = new PagedSortedTypedQuery(
        cedarConfig.getResourceRESTAPI().getPagination())
        .resourceTypes(resourceTypes)
        .version(versionParam)
        .publicationStatus(publicationStatusParam)
        .categoryId(categoryIdParam)
        .sort(sortParam)
        .limit(limitParam)
        .offset(offsetParam);
    pagedSortedTypedQuery.setModified(ModifiedDateQuery.parse(modifiedAfterParam, modifiedBeforeParam));
    pagedSortedTypedQuery.queryParameters(uriInfo.getQueryParameters());
    pagedSortedTypedQuery.validate();

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);

    FolderServerFolder folder = folderSession.findFolderById(fid);
    if (folder == null) {
      return CedarResponse.notFound()
          .id(id)
          .errorKey(CedarErrorKey.FOLDER_NOT_FOUND)
          .message("The folder can not be found by id")
          .build();
    }

    ResourcePermissionServiceSession permissionServiceSession = dataServices.getResourcePermissionServiceSession(c);
    boolean hasRead = permissionServiceSession.userHasCapability(fid,
        org.metadatacenter.server.security.model.permission.resource.ResourceCapability.LIST_FOLDER_CONTENTS);
    if (!hasRead) {
      return CedarResponse.forbidden()
          .id(id)
          .errorKey(CedarErrorKey.NO_READ_ACCESS_TO_FOLDER)
          .message("You do not have read access to the folder")
          .build();
    }

    UriBuilder builder = uriInfo.getAbsolutePathBuilder();
    if (pagedSortedTypedQuery.getModified().after() != null) builder.queryParam(QP_MODIFIED_AFTER, ModifiedDateQuery.format(pagedSortedTypedQuery.getModified().after()));
    if (pagedSortedTypedQuery.getModified().before() != null) builder.queryParam(QP_MODIFIED_BEFORE, ModifiedDateQuery.format(pagedSortedTypedQuery.getModified().before()));
    if (pagedSortedTypedQuery.getCategoryId() != null) builder.queryParam(QP_CATEGORY_ID, pagedSortedTypedQuery.getCategoryId());
    URI absoluteURI = builder
        .queryParam(QP_RESOURCE_TYPES, pagedSortedTypedQuery.getResourceTypesAsString())
        .queryParam(QP_VERSION, pagedSortedTypedQuery.getVersionAsString())
        .queryParam(QP_PUBLICATION_STATUS, pagedSortedTypedQuery.getPublicationStatusAsString())
        .queryParam(QP_SORT, pagedSortedTypedQuery.getSortListAsString())
        .build();

    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);

    List<FolderServerResourceExtract> pathInfo = PathInfoBuilder.getResourcePath(folderSession, folder);

    FolderServerNodeListResponse r = NodeListUtil.findFolderContents(cedarConfig, folderSession, fid, absoluteURI.toString(), pathInfo, pagedSortedTypedQuery);
    try (var phase = GraphReadPhaseEvent.start("folder-access", r.getResources().size())) {
      var accessById = permissionSession.getResourceAccess(Stream.concat(
          pathInfo.stream(), r.getResources().stream()).map(FolderServerResourceExtract::getResourceId).distinct().toList());
      PathInfoBuilder.decoratePath(c, pathInfo, accessById);
      for (FolderServerResourceExtract resource : r.getResources()) {
        var access = accessById.get(resource.getId());
        PathInfoBuilder.addCurrentUserPermissions(access == null
            ? new ResourceAuthority(null, false)
            : access.authority(), resource);
        resource.setIsShared(access != null && access.shared());
      }
    }

    ProvenanceNameUtil.addProvenanceDisplayNames(r);
    return Response.ok(r).build();
  }

  @GET
  @Timed
  @Path("/{id}/contents-extract")
  @Operation(summary = "Get the content extracts of a folder", description = "Get the content extracts of a folder. Only "
      + "the enumerated fields will be returned. Multilevel field paths are not supported. It is intended to return "
      + "smaller payload if a lot of artifacts are expected to be returned.", tags = {"Folders", "Folder Contents", "Versioning"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A page of resources in the folder, each carrying only the "
          + "enumerated fields alongside its identifier and resource type",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ResourceListResponse"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findFolderContentsExtractById(
      @Parameter(description = "Folder identifier. Example: https://repo.metadatacenter.org/folders/"
          + "8bc64ab5-df6b-48c8-8c61-6c016245918e", required = true)
      @PathParam(PP_ID) String id,
      @Parameter(description = "Resource types as comma separated values. The allowed values are: 'folder', 'field', "
          + "'element', 'template', 'instance', 'value-constraint'")
      @QueryParam(QP_RESOURCE_TYPES) Optional<String> resourceTypes,
      @Parameter(description = "Version selector. It is only handled for template-fields, template-elements, value constraints and templates. "
          + "The allowed values are: 'latest', 'latest-by-status', 'all'",
          schema = @Schema(type = "string", allowableValues = {"latest", "latest-by-status", "all"}))
      @QueryParam(QP_VERSION) Optional<String> versionParam,
      @Parameter(description = "Publication status selector. It is only handled for template-fields, template-elements, value constraints and "
          + "templates. The allowed values are: 'bibo:draft', 'bibo:published', 'all'",
          schema = @Schema(type = "string", allowableValues = {"bibo:draft", "bibo:published", "all"}))
      @QueryParam(QP_PUBLICATION_STATUS) Optional<String> publicationStatusParam,
      @Parameter(description = "Sort field names as comma separated values. Prepending a field with '-' means descending "
          + "order on that field. The allowed values are: 'name', 'lastUpdatedOnTS', 'createdOnTS', 'foldersFirst'. "
          + "Prepend 'foldersFirst,' to group folders before artifacts, followed by the desired field and direction.")
      @QueryParam(QP_SORT) Optional<String> sortParam,
      @Parameter(description = "How many resources to return, from 1 to 500. Defaults to 100.",
          schema = @Schema(type = "integer", minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
      @Parameter(description = "How many resources to skip. Defaults to 0.",
          schema = @Schema(type = "integer", minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offsetParam,
      @Parameter(description = "Field name list, separated by comma. Paging links preserve this selection. When omitted, only @id and resourceType are returned.")
      @QueryParam(QP_FIELD_NAMES) Optional<String> fieldNamesParam,
      @Parameter(description = ModifiedDateQuery.AFTER_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_MODIFIED_AFTER) List<String> modifiedAfterParam,
      @Parameter(description = ModifiedDateQuery.BEFORE_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_MODIFIED_BEFORE) List<String> modifiedBeforeParam,
      @Parameter(description = "Category identifier. Only the artifacts in the category, or in any category beneath it, "
          + "are returned. Folders have no category. A value that is not an http or https address is refused with a 400.",
          schema = @Schema(type = "string", format = "uri"))
      @QueryParam(QP_CATEGORY_ID) Optional<String> categoryIdParam) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    id = linkedDataUtil.resolveResourceId(org.metadatacenter.model.CedarResourceType.FOLDER, id);

    if (id != null) {
      id = id.trim();
    }

    if (id == null || id.length() == 0) {
      throw new CedarProcessingException("You need to specify id as a request parameter!");
    }

    CedarFolderId fid = CedarFolderId.build(id);

    PagedSortedTypedQuery pagedSortedTypedQuery = new PagedSortedTypedQuery(
        cedarConfig.getResourceRESTAPI().getPagination())
        .resourceTypes(resourceTypes)
        .version(versionParam)
        .publicationStatus(publicationStatusParam)
        .categoryId(categoryIdParam)
        .sort(sortParam)
        .limit(limitParam)
        .offset(offsetParam);
    pagedSortedTypedQuery.setModified(ModifiedDateQuery.parse(modifiedAfterParam, modifiedBeforeParam));
    pagedSortedTypedQuery.queryParameters(uriInfo.getQueryParameters());
    pagedSortedTypedQuery.validate();

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);

    FolderServerFolder folder = folderSession.findFolderById(fid);
    if (folder == null) {
      return CedarResponse.notFound()
          .id(id)
          .errorKey(CedarErrorKey.FOLDER_NOT_FOUND)
          .message("The folder can not be found by id")
          .build();
    }

    ResourcePermissionServiceSession permissionServiceSession = dataServices.getResourcePermissionServiceSession(c);
    boolean hasRead = permissionServiceSession.userHasCapability(fid,
        org.metadatacenter.server.security.model.permission.resource.ResourceCapability.LIST_FOLDER_CONTENTS);
    if (!hasRead) {
      return CedarResponse.forbidden()
          .id(id)
          .errorKey(CedarErrorKey.NO_READ_ACCESS_TO_FOLDER)
          .message("You do not have read access to the folder")
          .build();
    }

    UriBuilder builder = uriInfo.getAbsolutePathBuilder();
    fieldNamesParam.ifPresent(value -> builder.queryParam(QP_FIELD_NAMES, value));
    if (pagedSortedTypedQuery.getModified().after() != null) builder.queryParam(QP_MODIFIED_AFTER, ModifiedDateQuery.format(pagedSortedTypedQuery.getModified().after()));
    if (pagedSortedTypedQuery.getModified().before() != null) builder.queryParam(QP_MODIFIED_BEFORE, ModifiedDateQuery.format(pagedSortedTypedQuery.getModified().before()));
    if (pagedSortedTypedQuery.getCategoryId() != null) builder.queryParam(QP_CATEGORY_ID, pagedSortedTypedQuery.getCategoryId());
    URI absoluteURI = builder
        .queryParam(QP_RESOURCE_TYPES, pagedSortedTypedQuery.getResourceTypesAsString())
        .queryParam(QP_VERSION, pagedSortedTypedQuery.getVersionAsString())
        .queryParam(QP_PUBLICATION_STATUS, pagedSortedTypedQuery.getPublicationStatusAsString())
        .queryParam(QP_SORT, pagedSortedTypedQuery.getSortListAsString())
        .build();

    List<String> fieldNameList = getAndCheckFieldNames(fieldNamesParam);

    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);

    List<FolderServerResourceExtract> pathInfo = PathInfoBuilder.getResourcePathExtract(c, folderSession, permissionSession, folder);

    FolderServerNodeMapListResponse r = findFolderContentsAsMaps(folderSession, fid, absoluteURI.toString(), pathInfo, pagedSortedTypedQuery,
        fieldNameList);

    boolean readCategories = fieldNameList != null && fieldNameList.contains("categories");

    CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);
    for (Map<String, Object> resourceMap : r.getResources()) {
      String resourceId = listed(resourceMap, "@id");
      String resourceTypeString = listed(resourceMap, "resourceType");
      if (readCategories) {
        CedarResourceType resourceType = CedarResourceType.forValue(resourceTypeString);
        if (resourceType == null) {
          throw new IllegalStateException("The folder listing names the unknown resource type " + resourceTypeString);
        }
        if (resourceType != CedarResourceType.FOLDER) {
          CedarArtifactId caid = CedarArtifactId.build(resourceId, resourceType);
          List<CedarCategoryId> categories = categorySession.getAttachedCategoryIds(caid);
          List<String> categoryList = new ArrayList<>();
          for (CedarCategoryId categoryId : categories) {
            categoryList.add(categoryId.getId());
          }
          resourceMap.put("categories", categoryList);
        }
      }
    }

    return Response.ok(r).build();
  }

  protected static @Nullable List<String> getAndCheckFieldNames(Optional<String> fieldNames) throws CedarAssertionException {
    if (fieldNames != null && fieldNames.isPresent()) {
      return Arrays.asList(fieldNames.get().split(","));
    }
    return null;
  }


  static FolderServerNodeMapListResponse findFolderContentsAsMaps(FolderServiceSession folderSession, CedarFolderId folderId, String absoluteUrl,
                                                                   List<FolderServerResourceExtract> pathInfo,
                                                                   PagedSortedTypedQuery pagedSortedTypedQuery, @Nullable List<String> fieldNameList) {
    FolderServerNodeMapListResponse r = new FolderServerNodeMapListResponse();
    r.setNodeListQueryType(NodeListQueryType.FOLDER_CONTENT);

    NodeListRequest req = NodeListUtil.buildNodeListRequest(pagedSortedTypedQuery);

    r.setRequest(req);

    List<Map<String, Object>> resources = folderSession.findFolderContentsExtractMap(folderId, req, fieldNameList);

    long total = folderSession.findFolderContentsCount(folderId, req);

    r.setTotalCount(total);
    r.setCurrentOffset(req.getOffset());

    r.setResources(resources);

    r.setPathInfo(pathInfo);

    r.setPaging(LinkHeaderUtil.getPagingLinkHeaders(absoluteUrl, total, req.getLimit(), req.getOffset()));

    return r;
  }


  /** A property every resource in a folder listing carries. */
  private static String listed(Map<String, Object> resource, String key) {
    Object value = resource.get(key);
    if (value == null)
      throw new IllegalStateException("A folder listing holds a resource without " + key);
    return value.toString();
  }
}
