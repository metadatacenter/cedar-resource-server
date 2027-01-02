package org.metadatacenter.cedar.resource.resources;

import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.Explode;
import io.swagger.v3.oas.annotations.enums.ParameterStyle;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.cedar.resource.resources.swaggermodel.TermSourcesResponse;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.server.search.elasticsearch.worker.TermSourceList;
import org.metadatacenter.util.http.DateRangeQuery;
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
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

@Path("/")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Search")
@SecurityRequirement(name = "api_key")
public class SearchResource extends AbstractSearchResource {

  private static final int MAX_TERM_SOURCES = 100;
  private static final int DEFAULT_TERM_SOURCES = 50;

  public SearchResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  @GET
  @Timed
  @Path("/search")
  @Operation(summary = "Search resources", description = "Omit all parameters to request the default page of resources the caller can access. "
          + "Some criteria cannot be combined. The response identifies the type of search performed.", tags = {"Search", "Template Fields", "Template Elements", "Templates", "Template Instances", "Folders",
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
  public Response search(
      @Parameter(description = QUERY_DESCRIPTION)
      @QueryParam(QP_Q) Optional<String> q,
      @Parameter(description = Q_FIELDS_DESCRIPTION, schema = @Schema(type = "string", example = "name,description"))
      @QueryParam(QP_Q_FIELDS) List<String> qFieldsParams,
      @Parameter(description = "Artifact id. If passed, only the artifact or folder with the given id will be returned.")
      @QueryParam(QP_ID) Optional<String> id,
      @Parameter(description = "Resource types as comma separated values. The allowed values are: 'folder', 'field', "
          + "'element', 'template', 'instance', 'value-constraint'")
      @QueryParam(QP_RESOURCE_TYPES) Optional<String> resourceTypes,
      @Parameter(description = "Version selector. It is only handled for template-fields, template-elements, value constraints and "
          + "templates. The allowed values are: 'latest', 'latest-by-status', 'all'",
          schema = @Schema(type = "string", allowableValues = {"latest", "latest-by-status", "all"}))
      @QueryParam(QP_VERSION) Optional<String> versionParam,
      @Parameter(description = PUBLICATION_STATUS_DESCRIPTION,
          schema = @Schema(type = "string", allowableValues = {"bibo:draft", "bibo:published", "all"}))
      @QueryParam(QP_PUBLICATION_STATUS) Optional<String> publicationStatusParam,
      @Parameter(description = MIN_VERSION_DESCRIPTION, schema = @Schema(type = "string", example = "1.0"))
      @QueryParam(QP_MIN_VERSION) Optional<String> minVersionParam,
      @Parameter(description = MAX_VERSION_DESCRIPTION, schema = @Schema(type = "string", example = "1"))
      @QueryParam(QP_MAX_VERSION) Optional<String> maxVersionParam,
      @Parameter(description = IS_BASED_ON_DESCRIPTION)
      @QueryParam(QP_IS_BASED_ON) Optional<String> isBasedOnParam,
      @Parameter(description = BOOLEAN_PATH_DESCRIPTION,
          style = ParameterStyle.FORM, explode = Explode.TRUE,
          array = @ArraySchema(minItems = 1, maxItems = 10, schema = @Schema(type = "string")))
      @QueryParam(QP_BOOLEAN_PATH) List<String> booleanPaths,
      @Parameter(description = BOOLEAN_ANSWER_DESCRIPTION,
          style = ParameterStyle.FORM, explode = Explode.TRUE,
          array = @ArraySchema(minItems = 1, maxItems = 10,
              schema = @Schema(type = "string", allowableValues = {"true", "false", "answered", "unanswered"})))
      @QueryParam(QP_BOOLEAN_ANSWER) List<String> booleanAnswers,
      @Parameter(description = SORT_DESCRIPTION)
      @QueryParam(QP_SORT) Optional<String> sortParam,
      @Parameter(description = "How many resources to return, from 1 to 500. Defaults to 100.",
          schema = @Schema(type = "integer", minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
      @Parameter(description = "How many resources to skip. Defaults to 0.",
          schema = @Schema(type = "integer", minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offsetParam,
      @Parameter(description = SHARING_DESCRIPTION,
          schema = @Schema(type = "string", allowableValues = {"shared-with-me", "shared-with-everybody", "owned-by-me"}))
      @QueryParam(QP_SHARING) Optional<String> sharing,
      @Parameter(description = OWNED_BY_DESCRIPTION, schema = @Schema(type = "string", example = "me"))
      @QueryParam(QP_OWNED_BY) List<String> ownedByParams,
      @Parameter(description = CREATED_BY_DESCRIPTION, schema = @Schema(type = "string", example = "me"))
      @QueryParam(QP_CREATED_BY) List<String> createdByParams,
      @Parameter(description = "Search mode. The only value currently supported is 'special-folders'. If passed, the "
          + "list of special folders will be returned ('/Shared', etc.)",
          schema = @Schema(type = "string", allowableValues = {"special-folders"}))
      @QueryParam(QP_MODE) Optional<String> mode,
      @Parameter(description = CATEGORY_ID_DESCRIPTION, schema = @Schema(type = "string", format = "uri"))
      @QueryParam(QP_CATEGORY_ID) List<String> categoryIdParams,
      @Parameter(description = CATEGORY_MATCH_DESCRIPTION,
          schema = @Schema(type = "string", allowableValues = {"any", "all"}, defaultValue = "any"))
      @QueryParam(QP_CATEGORY_MATCH) Optional<String> categoryMatchParam,
      @Parameter(description = ModifiedDateQuery.AFTER_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_MODIFIED_AFTER) List<String> modifiedAfterParam,
      @Parameter(description = ModifiedDateQuery.BEFORE_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_MODIFIED_BEFORE) List<String> modifiedBeforeParam,
      @Parameter(description = DateRangeQuery.CREATED_AFTER_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_CREATED_AFTER) List<String> createdAfterParam,
      @Parameter(description = DateRangeQuery.CREATED_BEFORE_DESCRIPTION, schema = @Schema(type = "string", format = "date-time"))
      @QueryParam(QP_CREATED_BEFORE) List<String> createdBeforeParam,
      @Parameter(description = DATATYPE_DESCRIPTION, schema = @Schema(type = "string", example = "iri,xsd:string"))
      @QueryParam(QP_DATATYPE) List<String> datatypeParams,
      @Parameter(description = VALUE_COUNT_DESCRIPTION, schema = @Schema(type = "integer", minimum = "1"))
      @QueryParam(QP_VALUE_COUNT) Optional<Integer> valueCountParam,
      @Parameter(description = MIN_VALUES_DESCRIPTION, schema = @Schema(type = "integer", minimum = "1"))
      @QueryParam(QP_MIN_VALUES) Optional<Integer> minValuesParam,
      @Parameter(description = MAX_VALUES_DESCRIPTION, schema = @Schema(type = "integer", minimum = "1"))
      @QueryParam(QP_MAX_VALUES) Optional<Integer> maxValuesParam,
      @Parameter(description = TERM_SOURCE_DESCRIPTION, schema = @Schema(type = "string", example = "NCIT,HP"))
      @QueryParam(QP_TERM_SOURCE) List<String> termSourceParams,
      @Parameter(description = SOURCE_SYSTEM_DESCRIPTION, schema = @Schema(type = "string", example = "bioportal,fhir"))
      @QueryParam(QP_SOURCE_SYSTEM) List<String> sourceSystemParams,
      @Parameter(description = RULE_KIND_DESCRIPTION, schema = @Schema(type = "string", example = "enumerated,branch"))
      @QueryParam(QP_RULE_KIND) List<String> ruleKindParams,
      @Parameter(description = FOLDER_ID_DESCRIPTION, schema = @Schema(type = "string"))
      @QueryParam(QP_FOLDER_ID) Optional<String> folderIdParam,
      @Parameter(description = IS_OPEN_DESCRIPTION, schema = @Schema(type = "boolean"))
      @QueryParam(QP_IS_OPEN) Optional<Boolean> isOpenParam) throws CedarException {

    Optional<String> continuationParam = Optional.ofNullable(uriInfo.getQueryParameters().getFirst(QP_CONTINUATION));
    SearchExtraParams extra = new SearchExtraParams(
        qFieldsParams, minVersionParam, maxVersionParam, createdAfterParam, createdBeforeParam,
        ownedByParams, createdByParams, categoryIdParams, categoryMatchParam,
        termSourceParams, sourceSystemParams, ruleKindParams, folderIdParam, isOpenParam);
    return super.search(q, id, resourceTypes, versionParam, publicationStatusParam, isBasedOnParam, booleanPaths,
        booleanAnswers, sortParam, limitParam, offsetParam, sharing, mode, continuationParam, modifiedAfterParam,
        modifiedBeforeParam, datatypeParams, valueCountParam, minValuesParam, maxValuesParam, extra, false);
  }

  @GET
  @Timed
  @Path("/search/term-sources")
  @Operation(summary = "List vocabularies to search by",
      description = "Lists the vocabularies cited by the value constraints and fields the caller can read. "
          + "Each is a value the 'term_source' parameter of a search accepts.",
      tags = {"Search", "Value Constraints", "Template Fields"})
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "The matching vocabularies",
          content = @Content(schema = @Schema(implementation = TermSourcesResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error"),
      @ApiResponse(responseCode = "503", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "The search index is unavailable")
  })
  public Response termSources(
      @Parameter(description = "Text a vocabulary's acronym must contain, whatever its case. Omit it to list every vocabulary.",
          schema = @Schema(type = "string", example = "loinc"))
      @QueryParam(QP_Q) Optional<String> q,
      @Parameter(description = "How many vocabularies to return, from 1 to 100. Defaults to 50.",
          schema = @Schema(type = "integer", minimum = "1", maximum = "100", defaultValue = "50"))
      @QueryParam(QP_LIMIT) Optional<Integer> limitParam) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    int limit = limitParam.orElse(DEFAULT_TERM_SOURCES);
    if (limit < 1 || limit > MAX_TERM_SOURCES) {
      throw new CedarAssertionException("limit must be between 1 and " + MAX_TERM_SOURCES + ".")
          .parameter(QP_LIMIT, limit).badRequest();
    }
    TermSourceList found = nodeSearchingService().findTermSources(c.requireCedarUser(), q.orElse(""), TERM_TOKEN, limit);
    return Response.ok(new TermSourcesResponse(found.totalCount(), found.termSources())).build();
  }
}
