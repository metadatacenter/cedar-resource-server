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
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;

import org.metadatacenter.util.http.ModifiedDateQuery;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Optional;

import static org.metadatacenter.constant.CedarQueryParameters.*;

@Path("/")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Search")
@SecurityRequirement(name = "api_key")
public class SearchDeepResource extends AbstractSearchResource {

  public SearchDeepResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @GET
  @Timed
  @Path("/search-deep")
  @Operation(summary = "Search resources", description = "Search resources using different criteria. This call can go further than 10.000 resources, "
          + "by offset or, for a whole result set, by following the continuation each answer carries. It is "
          + "not intended for everyday use. All of the parameters are optional, but you need to provide at least "
          + "one search criteria. The parameters can be combined, but not all of the combinations will work. You "
          + "can see the type of the executed search in the response body.", tags = {"Search", "Template Fields", "Template Elements", "Templates", "Template Instances", "Folders",
          "Folder Contents", "Versioning"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "A page of resources matching the search",
          content = @Content(schema = @Schema(ref = "#/components/schemas/ResourceListResponse"))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response searchDeep(
      @Parameter(description = QUERY_DESCRIPTION)
      @QueryParam(QP_Q) Optional<String> q,
      @Parameter(description = "Artifact id. If passed, only the artifact or folder with the given id will be returned.")
      @QueryParam(QP_ID) Optional<String> id,
      @Parameter(description = "Resource types as comma separated values. The allowed values are: 'folder', 'field', "
          + "'element', 'template', 'instance', 'value-constraint'")
      @QueryParam(QP_RESOURCE_TYPES) Optional<String> resourceTypes,
      @Parameter(description = "Version selector. It is only handled for template-fields, template-elements, value constraints and "
          + "templates. The allowed values are: 'latest', 'latest-by-status', 'all'",
          schema = @Schema(type = "string", allowableValues = {"latest", "latest-by-status", "all"}))
      @QueryParam(QP_VERSION) Optional<String> versionParam,
      @Parameter(description = "Publication status selector. It is only handled for template-fields, template-elements, value constraints "
          + "and templates. The allowed values are: 'bibo:draft', 'bibo:published', 'all'",
          schema = @Schema(type = "string", allowableValues = {"bibo:draft", "bibo:published", "all"}))
      @QueryParam(QP_PUBLICATION_STATUS) Optional<String> publicationStatusParam,
      @Parameter(description = "Template identifier. Returns instances of this template revision. Optionally specify both "
          + "boolean_path and boolean_answer to search indexed answers. This accepts "
          + "no other selector or filter, so a request that also passes a text query in 'q', 'resource_types', an "
          + "'id', a 'sharing' view, a 'mode' or a 'category_id' is refused with a 400. So is one that passes a "
          + "'version' or 'publication_status' other than 'all'.")
      @QueryParam(QP_IS_BASED_ON) Optional<String> isBasedOnParam,
      @Parameter(description = "Declared Boolean field as a JSON Pointer, for example /Samples/Frozen. "
          + "Omit array positions. Requires is_based_on and boolean_answer.")
      @QueryParam(QP_BOOLEAN_PATH) List<String> booleanPaths,
      @Parameter(description = "Match an instance once if any occurrence has this Boolean value. Answered requires "
          + "at least one native Boolean. Unanswered requires a declared field and no native answer. "
          + "Requires is_based_on and boolean_path. Older records need typed indexing before they can match.",
          schema = @Schema(type = "string", allowableValues = {"true", "false", "answered", "unanswered"}))
      @QueryParam(QP_BOOLEAN_ANSWER) List<String> booleanAnswers,
      @Parameter(description = "Sort field names as comma separated values. Prepending a field with '-' means descending "
          + "order on that field. The allowed values are: 'name', 'lastUpdatedOnTS', 'createdOnTS', 'foldersFirst'. "
          + "Prepend 'foldersFirst,' to group folders before artifacts, followed by the desired field and direction. "
          + "A search for text that names no field ranks its results by best match, an exact name first.")
      @QueryParam(QP_SORT) Optional<String> sortParam,
      @Parameter(description = "How many resources to return, from 1 to 500. Defaults to 100.",
          schema = @Schema(type = "integer", minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
      @Parameter(description = "How many resources to skip. Defaults to 0. This call walks to the offset a page at a time, so a "
          + "configured maximum bounds the walk; a larger offset is refused with a 400.",
          schema = @Schema(type = "integer", minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offsetParam,
      @Parameter(description = "Sharing modifier for the search. Only the artifacts and folder matching the criteria will "
          + "be returned. With category_id, both filters are applied before sorting, pagination and totalCount, "
          + "whether q is omitted or q=*.")
      @QueryParam(QP_SHARING) Optional<String> sharing,
      @Parameter(description = "Search mode. The only value currently supported is 'special-folders'. If passed, the "
          + "list of special folders will be returned ('/Shared', etc.)",
          schema = @Schema(type = "string", allowableValues = {"special-folders"}))
      @QueryParam(QP_MODE) Optional<String> mode,
      @Parameter(description = "Category identifier. Returns the artifacts in the category. A value "
          + "that is not an http or https address is refused with a 400.", schema = @Schema(type = "string", format = "uri"))
      @QueryParam(QP_CATEGORY_ID) Optional<String> categoryIdParam,
      @Parameter(description = "Where to carry on from, instead of an offset. Pass 'start' for the first "
          + "page, then the 'continuation' each answer carries until an answer has none, which is the "
          + "end of the results. A page costs the same wherever it falls, so this is the way to read a "
          + "whole result set. The query, filters, sort and user must stay as they were, and the walk "
          + "reads one snapshot of the index, so rows created or deleted while it runs do not move it.")
      @QueryParam(QP_CONTINUATION) Optional<String> continuationParam,
      @Parameter(description = ModifiedDateQuery.AFTER_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_MODIFIED_AFTER) List<String> modifiedAfterParam,
      @Parameter(description = ModifiedDateQuery.BEFORE_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_MODIFIED_BEFORE) List<String> modifiedBeforeParam,
      @Parameter(description = DATATYPE_DESCRIPTION, schema = @Schema(type = "string", example = "iri,xsd:string"))
      @QueryParam(QP_DATATYPE) List<String> datatypeParams,
      @Parameter(description = VALUE_COUNT_DESCRIPTION, schema = @Schema(type = "integer", minimum = "1"))
      @QueryParam(QP_VALUE_COUNT) Optional<Integer> valueCountParam,
      @Parameter(description = MIN_VALUES_DESCRIPTION, schema = @Schema(type = "integer", minimum = "1"))
      @QueryParam(QP_MIN_VALUES) Optional<Integer> minValuesParam,
      @Parameter(description = MAX_VALUES_DESCRIPTION, schema = @Schema(type = "integer", minimum = "1"))
      @QueryParam(QP_MAX_VALUES) Optional<Integer> maxValuesParam) throws CedarException {

    return super.search(q, id, resourceTypes, versionParam, publicationStatusParam, isBasedOnParam, booleanPaths,
        booleanAnswers, sortParam,
        limitParam, offsetParam, sharing, mode, categoryIdParam, continuationParam, modifiedAfterParam,
        modifiedBeforeParam, datatypeParams, valueCountParam, minValuesParam, maxValuesParam, true);
  }
}
