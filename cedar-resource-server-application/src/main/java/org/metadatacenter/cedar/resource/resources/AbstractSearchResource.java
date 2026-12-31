package org.metadatacenter.cedar.resource.resources;

import org.jspecify.annotations.Nullable;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import org.metadatacenter.bridge.PathInfoBuilder;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarCategoryId;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FileSystemResource;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.extract.FolderServerCategoryExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerSchemaArtifactExtract;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.NodeListQueryType;
import org.metadatacenter.model.request.NodeListQueryTypeDetector;
import org.metadatacenter.model.request.NodeListRequest;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.search.PossibleValues;
import org.metadatacenter.server.CategoryServiceSession;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.cache.user.ProvenanceNameUtil;
import org.metadatacenter.server.jsonld.UnresolvableIdentifierException;
import org.metadatacenter.server.search.elasticsearch.service.DeepSearchPageResponse;
import org.metadatacenter.server.search.elasticsearch.worker.BooleanAnswerFilter;
import org.metadatacenter.server.search.elasticsearch.worker.CategoryMatch;
import org.metadatacenter.server.search.elasticsearch.worker.SearchFilters;
import org.metadatacenter.server.search.elasticsearch.worker.SearchQueryField;
import org.metadatacenter.server.search.elasticsearch.worker.ValueCountFilter;
import org.metadatacenter.server.search.elasticsearch.worker.VersionRangeFilter;
import org.metadatacenter.server.search.util.SearchPhaseEvent;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.auth.NodeSharePermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapabilityPolicy;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.TrustedByUtil;
import org.metadatacenter.util.http.CedarURIBuilder;
import org.metadatacenter.util.http.DateRangeQuery;
import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.http.PagedSortedTypedQuery;
import org.metadatacenter.util.http.PagedSortedTypedSearchQuery;
import org.metadatacenter.util.http.SearchContinuation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import static org.metadatacenter.constant.CedarQueryParameters.*;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

public abstract class AbstractSearchResource extends AbstractResourceServerResource {

  protected static final String QP_BOOLEAN_PATH = "boolean_path";
  protected static final String QP_BOOLEAN_ANSWER = "boolean_answer";
  /** Keeps only value constraints and fields of the given datatypes, one or several separated by commas. */
  protected static final String QP_DATATYPE = "datatype";
  /** Keeps only value constraints and fields with exactly this many indexed answers. */
  protected static final String QP_VALUE_COUNT = "value_count";
  /** Keeps only value constraints and fields with at least this many indexed answers. */
  protected static final String QP_MIN_VALUES = "min_values";
  /** Keeps only value constraints and fields with at most this many indexed answers. */
  protected static final String QP_MAX_VALUES = "max_values";
  static final String QUERY_DESCRIPTION =
      "Search query. Plain words are looked up in names, descriptions, versions and identifiers (or restricted via "
          + "'q_fields'). 'field:value' searches the fields of artifacts by name and value. '[pv]answer' finds value "
          + "constraints and fields whose listed or locally expanded (<= 1,000 terms) answers match the word, phrase, "
          + "code/CURIE, IRI or synonym, and '[pv]=answer' matches an exact whole answer, code/CURIE or IRI. "
          + "Quoted phrases, the wildcards * and ?, AND, OR, NOT and parentheses are supported.";
  static final String Q_FIELDS_DESCRIPTION =
      "Restricts plain (unprefixed) text terms in 'q' to one or more comma-separated or repeated fields: 'name', "
          + "'description', 'identifier'. Does not restrict '[pv]' or 'field:value' predicates in 'q'. Unknown or "
          + "blank values are refused with a 400.";
  static final String PUBLICATION_STATUS_DESCRIPTION =
      "Publication status selector. The allowed values are: 'bibo:draft', 'bibo:published', 'all'. When set to "
          + "'bibo:draft' or 'bibo:published', only schema artifacts (template-fields, template-elements, value "
          + "constraints and templates) carrying that status are returned; non-versioned resources (folders and "
          + "instances) are excluded.";
  static final String MIN_VERSION_DESCRIPTION =
      "Inclusive minimum semantic version bound for schema artifacts, formatted as 'M', 'M.m', or 'M.m.p' "
          + "(segments 0..2147483647, no leading zeros). 'M' means >= M.0.0 and 'M.m' means >= M.m.0. Excludes "
          + "non-versioned resources (folders and instances). Can not be combined with 'id', 'is_based_on' or 'mode'.";
  static final String MAX_VERSION_DESCRIPTION =
      "Inclusive maximum semantic version bound for schema artifacts, formatted as 'M', 'M.m', or 'M.m.p' "
          + "(segments 0..2147483647, no leading zeros). 'M' means <= M.2147483647.2147483647 (for example "
          + "'max_version=0' matches all 0.x.x versions) and 'M.m' means <= M.m.2147483647. Excludes non-versioned "
          + "resources (folders and instances). Can not be combined with 'id', 'is_based_on' or 'mode'.";
  static final String IS_BASED_ON_DESCRIPTION =
      "Template identifier. Returns instances of this template revision. Composes freely with 'q', 'category_id', "
          + "'category_match', 'sharing', 'owned_by', 'created_by', 'created_after', 'created_before', "
          + "'modified_after', 'modified_before', 'folder_id', 'is_open', and 1 to 10 paired "
          + "'boolean_path'/'boolean_answer' predicates. Refuses non-instance 'resource_types', 'id', 'mode', "
          + "'datatype', 'value_count', 'min_values', 'max_values', 'term_source', 'source_system', 'rule_kind', "
          + "'min_version', 'max_version', or a 'version' or 'publication_status' other than 'all' with a 400.";
  static final String BOOLEAN_PATH_DESCRIPTION =
      "Declared Boolean field as a JSON Pointer, for example /Samples/Frozen. Omit array positions. Repeat up to "
          + "10 times paired in order with 'boolean_answer'; pairs are ANDed. Requires 'is_based_on' and an equal "
          + "number of 'boolean_answer' values.";
  static final String BOOLEAN_ANSWER_DESCRIPTION =
      "Match an instance once if any occurrence has this Boolean value. Answered requires at least one native "
          + "Boolean. Unanswered requires a declared field and no native answer. Repeat up to 10 times paired in "
          + "order with 'boolean_path'; pairs are ANDed. Requires 'is_based_on' and an equal number of "
          + "'boolean_path' values. Older records need typed indexing before they can match.";
  static final String SORT_DESCRIPTION =
      "Sort field names as comma separated values. Prepending a field with '-' means descending order on that "
          + "field. The allowed values are: 'name', 'lastUpdatedOnTS', 'createdOnTS', 'version', 'foldersFirst'. "
          + "Prepend 'foldersFirst,' to group folders before artifacts, followed by the desired field and direction. "
          + "'version' sorts numerically by semantic version with unversioned resources last. A search for text that "
          + "names no field ranks its results by best match, an exact name first.";
  static final String SHARING_DESCRIPTION =
      "Sharing modifier for the search. Allowed values are 'shared-with-me', 'shared-with-everybody', and "
          + "'owned-by-me'. Plain 'shared-with-me' and 'shared-with-everybody' browse requests (with no 'q' and no "
          + "content/advanced filters) return only directly shared folders and artifacts without flattening "
          + "descendants. Adding 'q' (including 'q=*') or any content/advanced filter searches all matching "
          + "descendants inside shared folders. Filters are applied before sorting, pagination and totalCount.";
  static final String OWNED_BY_DESCRIPTION =
      "Filter by owner user identifier, repeatable or comma-separated (up to 20 values). Accepts a UUID, "
          + "'users/<uuid>', 'me', or a full user IRI. Matches resources owned by any listed user. Can not be "
          + "combined with 'id' or 'mode'.";
  static final String CREATED_BY_DESCRIPTION =
      "Filter by creator user identifier, repeatable or comma-separated (up to 20 values). Accepts a UUID, "
          + "'users/<uuid>', 'me', or a full user IRI. Matches resources created by any listed user. Can not be "
          + "combined with 'id' or 'mode'.";
  static final String CATEGORY_ID_DESCRIPTION =
      "Category identifier(s), repeatable or comma-separated (up to 20 values). Each value must be a full http or "
          + "https category IRI; otherwise the request is refused with a 400. When multiple categories are supplied, "
          + "'category_match' selects whether any ('any', default) or all ('all') must match.";
  static final String CATEGORY_MATCH_DESCRIPTION =
      "How multiple 'category_id' values are combined: 'any' (default, OR) or 'all' (AND). Unknown values are "
          + "refused with a 400.";

  static final String DATATYPE_DESCRIPTION = "Datatypes as comma separated values, such as "
      + "'xsd:string', 'xsd:duration', or 'iri,xsd:decimal'. When passed, only value constraints and fields whose "
      + "datatype is one of them are returned, counted before paging. A resource indexed before its datatype was "
      + "recorded matches none until it is indexed again. It can not be combined with 'id', 'is_based_on' or 'mode'.";
  static final String VALUE_COUNT_DESCRIPTION = "Exact number of indexed answers (>= 1) a value constraint or field "
      + "must hold, counted before paging (including uncapped totals above 1,000 when reported by terminology "
      + "expansion). Useful with '[pv]=' to find exact value constraints (for example 'value_count=2' with "
      + "'[pv]=Yes AND [pv]=No'). Can not be combined with 'min_values', 'max_values', 'id', 'is_based_on' or 'mode'.";
  static final String MIN_VALUES_DESCRIPTION = "Inclusive minimum number of indexed answers (>= 1) a value constraint "
      + "or field must hold, counted before paging (including uncapped totals above 1,000 when reported by "
      + "terminology expansion). Can not be combined with 'value_count', 'id', 'is_based_on' or 'mode'.";
  static final String MAX_VALUES_DESCRIPTION = "Inclusive maximum number of indexed answers (>= 1) a value constraint "
      + "or field must hold, counted before paging (including uncapped totals above 1,000 when reported by "
      + "terminology expansion). Can not be combined with 'value_count', 'id', 'is_based_on' or 'mode'.";
  static final String TERM_SOURCE_DESCRIPTION =
      "Vocabulary or code-system acronym(s), repeatable or comma-separated (up to 20 values, for example "
          + "'NCIT,HP,LOINC'). Matches value constraints and fields citing any listed source (case-insensitive), "
          + "including whole-ontology and unexpanded rules above 1,000 terms. Can not be combined with 'id', "
          + "'is_based_on' or 'mode'.";
  static final String SOURCE_SYSTEM_DESCRIPTION =
      "Terminology source system(s), repeatable or comma-separated (up to 20 values, for example "
          + "'bioportal,fhir,comptox'). Matches value constraints and fields drawing from any listed source system "
          + "(case-insensitive). Can not be combined with 'id', 'is_based_on' or 'mode'.";
  static final String RULE_KIND_DESCRIPTION =
      "Value-constraint rule shape(s), repeatable or comma-separated. Allowed values are: 'enumerated', 'branch', "
          + "'ontology', 'reference', 'intersection'. Matches value constraints and fields containing "
          + "any listed rule kind. Can not be combined with 'id', 'is_based_on' or 'mode'.";
  static final String FOLDER_ID_DESCRIPTION =
      "Folder identifier (UUID, 'folders/<uuid>', or full folder IRI). Matches readable resources anywhere beneath "
          + "the folder. Unreadable folders return 0 hits without disclosing existence. Can not be combined with "
          + "'id' or 'mode'.";
  static final String IS_OPEN_DESCRIPTION =
      "Filters resources publicly readable on OpenView, either directly or through an open ancestor folder "
          + "('true' or 'false'). Non-boolean values are refused with a 400. Can not be combined with 'id' or 'mode'.";
  private static final Pattern DATATYPE =
      Pattern.compile("iri|[A-Za-z][A-Za-z0-9_-]*:[A-Za-z][A-Za-z0-9_.-]*");
  private static final Pattern UUID_PATTERN =
      Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
  private static final Pattern TERM_TOKEN =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,99}");
  private static final int MAX_DATATYPES = 20;
  private static final int MAX_MULTI_VALUES = 20;
  private static final int MAX_BOOLEAN_FILTERS = 10;

  /** Bundles the V1 search filter query parameters cleanly for {@link #search} overloads. */
  public record SearchExtraParams(
      List<String> qFields,
      Optional<String> minVersion,
      Optional<String> maxVersion,
      List<String> createdAfter,
      List<String> createdBefore,
      List<String> ownedBy,
      List<String> createdBy,
      List<String> categoryIds,
      Optional<String> categoryMatch,
      List<String> termSources,
      List<String> sourceSystems,
      List<String> ruleKinds,
      Optional<String> folderId,
      Optional<Boolean> isOpen
  ) {
    public static final SearchExtraParams EMPTY = new SearchExtraParams(
        List.of(), Optional.empty(), Optional.empty(), List.of(), List.of(), List.of(), List.of(),
        List.of(), Optional.empty(), List.of(), List.of(), List.of(), Optional.empty(), Optional.empty());

    public SearchExtraParams {
      qFields = qFields == null ? List.of() : List.copyOf(qFields);
      minVersion = minVersion == null ? Optional.empty() : minVersion;
      maxVersion = maxVersion == null ? Optional.empty() : maxVersion;
      createdAfter = createdAfter == null ? List.of() : List.copyOf(createdAfter);
      createdBefore = createdBefore == null ? List.of() : List.copyOf(createdBefore);
      ownedBy = ownedBy == null ? List.of() : List.copyOf(ownedBy);
      createdBy = createdBy == null ? List.of() : List.copyOf(createdBy);
      categoryIds = categoryIds == null ? List.of() : List.copyOf(categoryIds);
      categoryMatch = categoryMatch == null ? Optional.empty() : categoryMatch;
      termSources = termSources == null ? List.of() : List.copyOf(termSources);
      sourceSystems = sourceSystems == null ? List.of() : List.copyOf(sourceSystems);
      ruleKinds = ruleKinds == null ? List.of() : List.copyOf(ruleKinds);
      folderId = folderId == null ? Optional.empty() : folderId;
      isOpen = isOpen == null ? Optional.empty() : isOpen;
    }

    public static SearchExtraParams withCategory(Optional<String> categoryId) {
      if (categoryId == null || categoryId.isEmpty()) {
        return EMPTY;
      }
      return new SearchExtraParams(
          List.of(), Optional.empty(), Optional.empty(), List.of(), List.of(), List.of(), List.of(),
          List.of(categoryId.get()), Optional.empty(), List.of(), List.of(), List.of(),
          Optional.empty(), Optional.empty());
    }
  }

  public AbstractSearchResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  public Response search(@QueryParam(QP_Q) Optional<String> q,
                         @QueryParam(QP_ID) Optional<String> id,
                         @QueryParam(QP_RESOURCE_TYPES) Optional<String> resourceTypes,
                         @QueryParam(QP_VERSION) Optional<String> versionParam,
                         @QueryParam(QP_PUBLICATION_STATUS) Optional<String> publicationStatusParam,
                         @QueryParam(QP_IS_BASED_ON) Optional<String> isBasedOnParam,
                         @QueryParam(QP_BOOLEAN_PATH) List<String> booleanPaths,
                         @QueryParam(QP_BOOLEAN_ANSWER) List<String> booleanAnswers,
                         @QueryParam(QP_SORT) Optional<String> sortParam,
                         @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
                         @QueryParam(QP_OFFSET) Optional<Integer> offsetParam,
                         @QueryParam(QP_SHARING) Optional<String> sharingParam,
                         @QueryParam(QP_MODE) Optional<String> modeParam,
                         @QueryParam(QP_CATEGORY_ID) Optional<String> categoryIdParam,
                         @QueryParam(QP_CONTINUATION) Optional<String> continuationParam,
                         @QueryParam(QP_MODIFIED_AFTER) List<String> modifiedAfterParam,
                         @QueryParam(QP_MODIFIED_BEFORE) List<String> modifiedBeforeParam,
                         @QueryParam(QP_DATATYPE) List<String> datatypeParams,
                         boolean searchDeep) throws CedarException {
    return search(q, id, resourceTypes, versionParam, publicationStatusParam, isBasedOnParam, booleanPaths,
        booleanAnswers, sortParam, limitParam, offsetParam, sharingParam, modeParam, categoryIdParam,
        continuationParam, modifiedAfterParam, modifiedBeforeParam, datatypeParams, Optional.empty(),
        Optional.empty(), Optional.empty(), searchDeep);
  }

  public Response search(@QueryParam(QP_Q) Optional<String> q,
                         @QueryParam(QP_ID) Optional<String> id,
                         @QueryParam(QP_RESOURCE_TYPES) Optional<String> resourceTypes,
                         @QueryParam(QP_VERSION) Optional<String> versionParam,
                         @QueryParam(QP_PUBLICATION_STATUS) Optional<String> publicationStatusParam,
                         @QueryParam(QP_IS_BASED_ON) Optional<String> isBasedOnParam,
                         @QueryParam(QP_BOOLEAN_PATH) List<String> booleanPaths,
                         @QueryParam(QP_BOOLEAN_ANSWER) List<String> booleanAnswers,
                         @QueryParam(QP_SORT) Optional<String> sortParam,
                         @QueryParam(QP_LIMIT) Optional<Integer> limitParam,
                         @QueryParam(QP_OFFSET) Optional<Integer> offsetParam,
                         @QueryParam(QP_SHARING) Optional<String> sharingParam,
                         @QueryParam(QP_MODE) Optional<String> modeParam,
                         @QueryParam(QP_CATEGORY_ID) Optional<String> categoryIdParam,
                         @QueryParam(QP_CONTINUATION) Optional<String> continuationParam,
                         @QueryParam(QP_MODIFIED_AFTER) List<String> modifiedAfterParam,
                         @QueryParam(QP_MODIFIED_BEFORE) List<String> modifiedBeforeParam,
                         @QueryParam(QP_DATATYPE) List<String> datatypeParams,
                         @QueryParam(QP_VALUE_COUNT) Optional<Integer> valueCountParam,
                         @QueryParam(QP_MIN_VALUES) Optional<Integer> minValuesParam,
                         @QueryParam(QP_MAX_VALUES) Optional<Integer> maxValuesParam,
                         boolean searchDeep) throws CedarException {
    return search(q, id, resourceTypes, versionParam, publicationStatusParam, isBasedOnParam, booleanPaths,
        booleanAnswers, sortParam, limitParam, offsetParam, sharingParam, modeParam, continuationParam,
        modifiedAfterParam, modifiedBeforeParam, datatypeParams, valueCountParam, minValuesParam, maxValuesParam,
        SearchExtraParams.withCategory(categoryIdParam), searchDeep);
  }

  protected Response search(Optional<String> q,
                            Optional<String> id,
                            Optional<String> resourceTypes,
                            Optional<String> versionParam,
                            Optional<String> publicationStatusParam,
                            Optional<String> isBasedOnParam,
                            List<String> booleanPaths,
                            List<String> booleanAnswers,
                            Optional<String> sortParam,
                            Optional<Integer> limitParam,
                            Optional<Integer> offsetParam,
                            Optional<String> sharingParam,
                            Optional<String> modeParam,
                            Optional<String> continuationParam,
                            List<String> modifiedAfterParam,
                            List<String> modifiedBeforeParam,
                            List<String> datatypeParams,
                            Optional<Integer> valueCountParam,
                            Optional<Integer> minValuesParam,
                            Optional<Integer> maxValuesParam,
                            SearchExtraParams extra,
                            boolean searchDeep) throws CedarException {

    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    String currentUserId = c.requireCedarUser().getId();

    id = id.map(linkedDataUtil::resolveResourceId);
    isBasedOnParam = isBasedOnParam.map(value -> linkedDataUtil.resolveResourceId(CedarResourceType.TEMPLATE, value));

    List<String> rawIsBasedOnParams = uriInfo.getQueryParameters().get(QP_IS_BASED_ON);
    List<BooleanAnswerFilter> answers = parseBooleanAnswers(isBasedOnParam, rawIsBasedOnParams,
        booleanPaths, booleanAnswers);
    List<String> datatypes = datatypes(datatypeParams);
    if (!datatypes.isEmpty() && (id.isPresent() || isBasedOnParam.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("The datatype filter can not be combined with id, is_based_on or mode.")
          .parameter(QP_DATATYPE, String.join(",", datatypes)).badRequest();
    }
    Optional<ValueCountFilter> valueCount = valueCountFilter(valueCountParam, minValuesParam, maxValuesParam);
    if (valueCount.isPresent() && (id.isPresent() || isBasedOnParam.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("The value_count/min_values/max_values filter can not be combined with id, is_based_on or mode.")
          .badRequest();
    }

    Set<SearchQueryField> qFields = parseQFields(extra.qFields());
    if (!qFields.isEmpty() && (id.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("q_fields can not be combined with id or mode.")
          .parameter(QP_Q_FIELDS, String.join(",", extra.qFields())).badRequest();
    }
    VersionRangeFilter versionRange = VersionRangeFilter.parse(extra.minVersion(), extra.maxVersion());
    if (!versionRange.isUnbounded() && (id.isPresent() || isBasedOnParam.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("min_version/max_version can not be combined with id, is_based_on or mode.")
          .badRequest();
    }
    ModifiedDateRange created = DateRangeQuery.parseCreated(extra.createdAfter(), extra.createdBefore());
    if (!created.isUnbounded() && (id.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("created_after/created_before can not be combined with id or mode.")
          .badRequest();
    }
    List<String> ownedBy = parseUserIds(QP_OWNED_BY, extra.ownedBy(), currentUserId, linkedDataUtil::getUserId);
    List<String> createdBy = parseUserIds(QP_CREATED_BY, extra.createdBy(), currentUserId, linkedDataUtil::getUserId);
    if ((!ownedBy.isEmpty() || !createdBy.isEmpty()) && (id.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("owned_by/created_by can not be combined with id or mode.")
          .badRequest();
    }
    List<String> categoryIds = parseCategoryIds(extra.categoryIds());
    CategoryMatch categoryMatch = parseCategoryMatch(extra.categoryMatch());
    List<String> termSources = parseTermTokens(QP_TERM_SOURCE, extra.termSources());
    if (!termSources.isEmpty() && (id.isPresent() || isBasedOnParam.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("term_source can not be combined with id, is_based_on or mode.")
          .parameter(QP_TERM_SOURCE, String.join(",", termSources)).badRequest();
    }
    List<String> sourceSystems = parseTermTokens(QP_SOURCE_SYSTEM, extra.sourceSystems());
    if (!sourceSystems.isEmpty() && (id.isPresent() || isBasedOnParam.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("source_system can not be combined with id, is_based_on or mode.")
          .parameter(QP_SOURCE_SYSTEM, String.join(",", sourceSystems)).badRequest();
    }
    List<String> ruleKinds = parseRuleKinds(extra.ruleKinds());
    if (!ruleKinds.isEmpty() && (id.isPresent() || isBasedOnParam.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("rule_kind can not be combined with id, is_based_on or mode.")
          .parameter(QP_RULE_KIND, String.join(",", ruleKinds)).badRequest();
    }
    String folderId = parseFolderId(extra.folderId(), value -> linkedDataUtil.resolveResourceId(CedarResourceType.FOLDER, value));
    if (folderId != null && (id.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("folder_id can not be combined with id or mode.")
          .parameter(QP_FOLDER_ID, extra.folderId().orElse("")).badRequest();
    }
    Boolean isOpen = extra.isOpen().orElse(null);
    if (isOpen != null && (id.isPresent() || modeParam.isPresent())) {
      throw new CedarAssertionException("is_open can not be combined with id or mode.")
          .parameter(QP_IS_OPEN, isOpen.toString()).badRequest();
    }

    Optional<String> firstCategoryOpt = categoryIds.isEmpty() ? Optional.empty() : Optional.of(categoryIds.get(0));
    NodeListQueryType nlqt = NodeListQueryTypeDetector.detect(q, id, isBasedOnParam, sharingParam, modeParam, firstCategoryOpt);
    SearchSharingFilter sharing;
    try {
      sharing = SearchSharingFilter.fromQuery(sharingParam.orElse(null));
    } catch (IllegalArgumentException e) {
      throw new CedarAssertionException(e.getMessage()).parameter(QP_SHARING, sharingParam.orElse("")).badRequest();
    }

    CedarURIBuilder builder = new CedarURIBuilder(uriInfo)
        .queryParam(QP_Q, q)
        .queryParams(QP_Q_FIELDS, extra.qFields())
        .queryParam(QP_ID, id.map(linkedDataUtil::resourceRequestId))
        .queryParam(QP_RESOURCE_TYPES, resourceTypes)
        .queryParam(QP_VERSION, versionParam)
        .queryParam(QP_PUBLICATION_STATUS, publicationStatusParam)
        .queryParam(QP_MIN_VERSION, extra.minVersion())
        .queryParam(QP_MAX_VERSION, extra.maxVersion())
        .queryParam(QP_IS_BASED_ON, isBasedOnParam.map(linkedDataUtil::resourceRequestId))
        .queryParams(QP_BOOLEAN_PATH, answers.stream().map(BooleanAnswerFilter::path).toList())
        .queryParams(QP_BOOLEAN_ANSWER, answers.stream().map(BooleanAnswerFilter::state).toList())
        .queryParam(QP_SORT, sortParam)
        .queryParam(QP_LIMIT, limitParam)
        .queryParam(QP_OFFSET, offsetParam)
        .queryParam(QP_SHARING, sharingParam)
        .queryParams(QP_OWNED_BY, extra.ownedBy())
        .queryParams(QP_CREATED_BY, extra.createdBy())
        .queryParam(QP_MODE, modeParam)
        .queryParams(QP_CATEGORY_ID, extra.categoryIds())
        .queryParam(QP_CATEGORY_MATCH, extra.categoryMatch())
        // Continuation links add their own token. Graph-backed listings accept "start" but page by
        // offset, so copying that token here would make the next link ask for two pages at once.
        .queryParam(QP_DATATYPE, datatypes.isEmpty() ? Optional.empty() : Optional.of(String.join(",", datatypes)))
        .queryParam(QP_VALUE_COUNT, valueCountParam)
        .queryParam(QP_MIN_VALUES, minValuesParam)
        .queryParam(QP_MAX_VALUES, maxValuesParam)
        .queryParams(QP_TERM_SOURCE, extra.termSources())
        .queryParams(QP_SOURCE_SYSTEM, extra.sourceSystems())
        .queryParams(QP_RULE_KIND, extra.ruleKinds())
        .queryParam(QP_FOLDER_ID, Optional.ofNullable(folderId).map(linkedDataUtil::resourceRequestId))
        .queryParam(QP_IS_OPEN, extra.isOpen());

    PagedSortedTypedSearchQuery pagedSearchQuery = new PagedSortedTypedSearchQuery(
        cedarConfig.getResourceRESTAPI().getPagination())
        .q(q)
        .id(id)
        .resourceTypes(resourceTypes)
        .version(versionParam)
        .publicationStatus(publicationStatusParam)
        .isBasedOn(isBasedOnParam)
        .categoryId(firstCategoryOpt)
        .mode(modeParam)
        .sharing(sharingParam)
        .sort(sortParam)
        .limit(limitParam)
        .offset(offsetParam);
    pagedSearchQuery.setModified(DateRangeQuery.parseModified(modifiedAfterParam, modifiedBeforeParam));
    pagedSearchQuery.queryParameters(uriInfo.getQueryParameters());
    pagedSearchQuery.validate();
    ModifiedDateRange modified = pagedSearchQuery.getModified();
    builder.queryParam(QP_MODIFIED_AFTER, Optional.ofNullable(modified.after()).map(DateRangeQuery::format));
    builder.queryParam(QP_MODIFIED_BEFORE, Optional.ofNullable(modified.before()).map(DateRangeQuery::format));
    builder.queryParam(QP_CREATED_AFTER, Optional.ofNullable(created.after()).map(DateRangeQuery::format));
    builder.queryParam(QP_CREATED_BEFORE, Optional.ofNullable(created.before()).map(DateRangeQuery::format));

    if (continuationParam.isPresent()) {
      if (!searchDeep) {
        throw new CedarAssertionException("A continuation is only served by /search-deep!")
            .parameter(QP_CONTINUATION, continuationParam.get())
            .badRequest();
      }
      if (offsetParam.isPresent()) {
        // One says where to carry on from and the other says how far in to start. A request holding
        // both is asking for two different pages.
        throw new CedarAssertionException("Pass a continuation or an offset, not both!")
            .parameter(QP_OFFSET, offsetParam.get())
            .badRequest();
      }
    }

    int limit = pagedSearchQuery.getLimit();
    int offset = pagedSearchQuery.getOffset();
    String queryString = pagedSearchQuery.getQ();
    String idString = pagedSearchQuery.getId();
    ResourceVersionFilter version = pagedSearchQuery.getVersion();
    ResourcePublicationStatusFilter publicationStatus = pagedSearchQuery.getPublicationStatus();
    List<String> sortList = pagedSearchQuery.getSortList();
    String isBasedOn = pagedSearchQuery.getIsBasedOn();
    String mode = pagedSearchQuery.getMode();

    FolderServerNodeListResponse r;
    String absoluteUrl = builder.build().toString();

    // Only single-resource lookup (?id=) and Community Folders (?mode=special-folders) remain on Neo4j.
    // All search views (VIEW_ALL, VIEW_SHARED_WITH_ME, VIEW_SHARED_WITH_EVERYBODY, SEARCH_IS_BASED_ON,
    // SEARCH_TERM, SEARCH_CATEGORY_ID) execute uniformly on OpenSearch.
    if (nlqt == NodeListQueryType.SEARCH_ID || nlqt == NodeListQueryType.VIEW_SPECIAL_FOLDERS) {

      if (continuationParam.isPresent() && !SearchContinuation.isStart(continuationParam.get())) {
        throw new CedarAssertionException("This graph-backed search uses offset pagination and cannot resume a continuation.")
            .badRequest();
      }
      r = performGraphDbSearch(c, pagedSearchQuery, nlqt, queryString, idString, version, publicationStatus,
          sharing, mode, sortList, limit, offset, created, categoryIds);

    } else {
      List<String> resourceTypeList = pagedSearchQuery.getResourceTypeAsStringList();
      boolean directSharingOnly = isDirectSharingOnly(sharing, queryString, qFields, categoryIds, datatypes,
          valueCount, termSources, sourceSystems, ruleKinds, versionRange, created, ownedBy, createdBy,
          folderId, isOpen, isBasedOn, answers);
      SearchFilters filters = SearchFilters.builder()
          .sharing(sharing)
          .directSharingOnly(directSharingOnly)
          .modified(modified)
          .created(created)
          .qFields(qFields)
          .versionRange(versionRange)
          .ownedBy(ownedBy)
          .createdBy(createdBy)
          .categoryIds(categoryIds)
          .categoryMatch(categoryMatch)
          .termSources(termSources)
          .sourceSystems(sourceSystems)
          .ruleKinds(ruleKinds)
          .isBasedOn(isBasedOn)
          .booleanAnswers(answers)
          .datatypes(datatypes)
          .valueCount(valueCount.orElse(null))
          .folderId(folderId)
          .isOpen(isOpen)
          .ownedElsewhere(ownedElsewhere(c, sharing, directSharingOnly))
          .build();

      // Keep OpenSearch relevance ranking when the caller passed a text query and no explicit sort;
      // otherwise preserve the default alphabetical sort ("name") for filter-only and wildcard views.
      boolean hasTextSearch = queryString != null && !queryString.isBlank()
          && !("*".equals(queryString.trim()) && qFields.isEmpty());
      if (sortParam.isEmpty() && hasTextSearch) {
        sortList = new ArrayList<>();
      }

      if (continuationParam.isPresent()) {
        return continuationPage(c, pagedSearchQuery, continuationParam.get(), queryString, idString, resourceTypeList,
            version, publicationStatus, sortList, limit, absoluteUrl, nlqt, filters);
      }
      if (searchDeep) pagedSearchQuery.validateDeepOffset();
      else pagedSearchQuery.validateShallowWindow(cedarConfig.getElasticsearchConfig().getMaxResultWindow());
      // Authorize the requested folder_id before running OpenSearch. Missing and unreadable folders
      // return an identical empty response without disclosing existence or directly shared children.
      if (folderId != null && !canReadFolder(c, folderId)) {
        r = emptyIndexedResponse(c, queryString, idString, pagedSearchQuery.getResourceTypeList(), version,
            publicationStatus, sortList, limit, offset, nlqt, filters);
      } else {
        // A page that held documents of deleted resources has had them removed. Asked again, the index
        // fills the page and counts only what exists; a second pass is needed only when the index
        // held more orphans than one page could show.
        for (int pass = 0; ; pass++) {
          r = searchDeep
              ? nodeSearchingService().searchDeep(c, queryString, idString, resourceTypeList, version, publicationStatus,
                  sortList, limit, offset, absoluteUrl, filters, false)
              : nodeSearchingService().search(c, queryString, idString, resourceTypeList, version, publicationStatus,
                  sortList, limit, offset, absoluteUrl, filters, false);
          if (!authorizeIndexedHits(c, r, true) || pass == ORPHAN_REPAIR_PASSES) break;
          nodeIndexingService().refreshIndex();
        }
      }
    }
    r.setNodeListQueryType(nlqt);
    Integer shallowWindowCap = (!searchDeep
        && nlqt != NodeListQueryType.SEARCH_ID
        && nlqt != NodeListQueryType.VIEW_SPECIAL_FOLDERS)
        ? cedarConfig.getElasticsearchConfig().getMaxResultWindow()
        : null;
    r.setPaging(LinkHeaderUtil.getPagingLinkHeaders(absoluteUrl, r.getTotalCount(), limit, offset, shallowWindowCap));
    ProvenanceNameUtil.addProvenanceDisplayNames(r);
    return Response.ok().entity(r).build();
  }

  /**
   * A page of a walk the caller drives. The first page is asked for by value, every page after it by
   * the token the previous one answered with, and the walk ends when a page comes back without one.
   */
  private Response continuationPage(CedarRequestContext c, PagedSortedTypedSearchQuery pagedSearchQuery,
                                    String continuationValue, @Nullable String queryString, @Nullable String idString,
                                    List<String> resourceTypeList, ResourceVersionFilter version,
                                    ResourcePublicationStatusFilter publicationStatus, List<String> sortList,
                                    int limit, String absoluteUrl, NodeListQueryType nlqt,
                                    SearchFilters filters) throws CedarException {
    String userId = c.requireCedarUser().getId();
    String fingerprint = SearchContinuation.fingerprint(queryString, idString, resourceTypeList,
        pagedSearchQuery.getVersionAsString(), pagedSearchQuery.getPublicationStatusAsString(),
        filters.singleCategoryId(), sortList, filters.modified(), filters.fingerprintFragment());

    SearchContinuation current = SearchContinuation.isStart(continuationValue)
        ? null
        : SearchContinuation.decode(continuationValue, userId, fingerprint);

    // Authorize the requested folder_id on every continuation page (including start and resumed tokens)
    // before touching OpenSearch, returning an identical empty response for missing and unreadable folders.
    if (filters.folderId() != null && !canReadFolder(c, filters.folderId())) {
      long rowsSeen = current == null ? 0 : current.getRowsSeen();
      FolderServerNodeListResponse empty = emptyIndexedResponse(c, queryString, idString,
          pagedSearchQuery.getResourceTypeList(), version, publicationStatus, sortList, limit,
          rowsSeen, nlqt, filters);
      empty.setPaging(LinkHeaderUtil.getContinuationLinkHeaders(absoluteUrl, limit, null));
      return Response.ok().entity(empty).build();
    }

    DeepSearchPageResponse page = nodeSearchingService().searchDeepPage(c, queryString, idString, resourceTypeList,
        version, publicationStatus, sortList, limit,
        current == null ? 0 : current.getRowsSeen(),
        current == null ? 0 : current.getTotalCount(),
        current == null ? null : current.getPointInTimeId(),
        current == null ? null : current.getSearchAfterValues(),
        absoluteUrl, filters, false);

    FolderServerNodeListResponse r = page.response();
    String nextContinuation = null;
    String resumePointInTimeId = page.pointInTimeId();
    Object[] resumeSearchAfter = page.nextSearchAfter();
    if (resumePointInTimeId != null && resumeSearchAfter != null) {
      long rowsSeen = r.getCurrentOffset() + r.getResources().size();
      nextContinuation = SearchContinuation
          .of(resumePointInTimeId, resumeSearchAfter, userId, fingerprint, rowsSeen, r.getTotalCount())
          .encode();
      r.setContinuation(nextContinuation);
    }
    // Advance through the snapshot's hits before filtering. Otherwise an empty denied page could
    // keep reissuing the same position. Ordering is historical; permission to disclose a hit is not.
    authorizeIndexedHits(c, r, false);
    r.setNodeListQueryType(nlqt);
    r.setPaging(LinkHeaderUtil.getContinuationLinkHeaders(absoluteUrl, limit, nextContinuation));
    ProvenanceNameUtil.addProvenanceDisplayNames(r);
    return Response.ok().entity(r).build();
  }

  /**
   * Parses 1..10 paired {@code boolean_path}/{@code boolean_answer} predicates scoped to a single {@code is_based_on}
   * template identifier.
   */
  static List<BooleanAnswerFilter> parseBooleanAnswers(Optional<String> isBasedOnParam,
                                                       @Nullable List<String> rawIsBasedOnParams,
                                                       @Nullable List<String> booleanPaths,
                                                       @Nullable List<String> booleanAnswers) throws CedarException {
    List<String> paths = booleanPaths == null ? List.of() : booleanPaths;
    List<String> answers = booleanAnswers == null ? List.of() : booleanAnswers;
    if (paths.isEmpty() && answers.isEmpty()) {
      return List.of();
    }
    if (isBasedOnParam.isEmpty() || (rawIsBasedOnParams != null && rawIsBasedOnParams.size() != 1)) {
      throw new CedarAssertionException("Specify is_based_on once when using boolean_path and boolean_answer.")
          .badRequest();
    }
    if (paths.size() != answers.size()) {
      throw new CedarAssertionException("Specify an equal number of boolean_path and boolean_answer parameters.")
          .badRequest();
    }
    if (paths.size() > MAX_BOOLEAN_FILTERS) {
      throw new CedarAssertionException("At most " + MAX_BOOLEAN_FILTERS
          + " boolean_path/boolean_answer pairs may be specified.")
          .badRequest();
    }
    List<BooleanAnswerFilter> filters = new ArrayList<>(paths.size());
    String template = isBasedOnParam.get();
    for (int i = 0; i < paths.size(); i++) {
      try {
        filters.add(new BooleanAnswerFilter(template, paths.get(i), answers.get(i)));
      } catch (IllegalArgumentException e) {
        throw new CedarAssertionException(e.getMessage()).badRequest();
      }
    }
    return List.copyOf(filters);
  }

  /** Parses comma-separated or repeated {@code q_fields} values ({@code name}, {@code description}, {@code identifier}). */
  static Set<SearchQueryField> parseQFields(@Nullable List<String> values) throws CedarException {
    if (values == null || values.isEmpty()) {
      return Set.of();
    }
    LinkedHashSet<SearchQueryField> fields = new LinkedHashSet<>();
    for (String value : values) {
      for (String token : (value == null ? "" : value).split(",", -1)) {
        String trimmed = token.trim();
        try {
          fields.add(SearchQueryField.fromValue(trimmed));
        } catch (IllegalArgumentException e) {
          throw new CedarAssertionException(e.getMessage())
              .parameter(QP_Q_FIELDS, value == null ? "" : value).badRequest();
        }
      }
    }
    return Set.copyOf(fields);
  }

  /** Parses comma-separated or repeated user identifiers (UUID, {@code users/<uuid>}, {@code me}, or full IRI; max 20). */
  static List<String> parseUserIds(String paramName, @Nullable List<String> values,
                                   String currentUserId, Function<String, String> userIdFromUuid) throws CedarException {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    LinkedHashSet<String> ids = new LinkedHashSet<>();
    for (String value : values) {
      for (String token : (value == null ? "" : value).split(",", -1)) {
        String trimmed = token.trim();
        if (trimmed.isEmpty()) {
          throw new CedarAssertionException(paramName + " must not contain blank user identifiers.")
              .parameter(paramName, value == null ? "" : value).badRequest();
        }
        String resolved;
        if ("me".equals(trimmed)) {
          resolved = currentUserId;
        } else if (trimmed.contains("://")) {
          if (!PagedSortedTypedQuery.isWebAddress(trimmed)) {
            throw new CedarAssertionException("Invalid user identifier in " + paramName + ": '" + trimmed + "'.")
                .parameter(paramName, trimmed).badRequest();
          }
          resolved = trimmed;
        } else {
          String uuid = trimmed.startsWith("users/") ? trimmed.substring("users/".length()) : trimmed;
          if (!UUID_PATTERN.matcher(uuid).matches()) {
            throw new CedarAssertionException("Invalid user identifier in " + paramName + ": '" + trimmed
                + "'. Expected a UUID, 'users/<uuid>', 'me', or a full user IRI.")
                .parameter(paramName, trimmed).badRequest();
          }
          resolved = userIdFromUuid.apply(uuid);
        }
        ids.add(resolved);
      }
    }
    if (ids.size() > MAX_MULTI_VALUES) {
      throw new CedarAssertionException("At most " + MAX_MULTI_VALUES + " user identifiers can be passed in " + paramName + ".")
          .parameter(paramName, String.join(",", ids)).badRequest();
    }
    return List.copyOf(ids);
  }

  /** Parses repeatable or comma-separated full http(s) category IRIs (max 20). */
  static List<String> parseCategoryIds(@Nullable List<String> values) throws CedarException {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    LinkedHashSet<String> ids = new LinkedHashSet<>();
    for (String value : values) {
      String raw = value == null ? "" : value;
      for (String token : raw.split(",", -1)) {
        if (!PagedSortedTypedQuery.isWebAddress(token)) {
          throw new CedarAssertionException("'category_id' must be the full identifier of a category, which is an "
              + "http or https address!")
              .parameter(QP_CATEGORY_ID, token).badRequest();
        }
        ids.add(token);
      }
    }
    if (ids.size() > MAX_MULTI_VALUES) {
      throw new CedarAssertionException("At most " + MAX_MULTI_VALUES + " categories can be filtered by.")
          .parameter(QP_CATEGORY_ID, String.join(",", ids)).badRequest();
    }
    return List.copyOf(ids);
  }

  /** Parses optional {@code category_match} ({@code any} or {@code all}, default {@code any}). */
  static CategoryMatch parseCategoryMatch(Optional<String> value) throws CedarException {
    if (value == null || value.isEmpty()) {
      return CategoryMatch.ANY;
    }
    try {
      return CategoryMatch.fromValue(value.get());
    } catch (IllegalArgumentException e) {
      throw new CedarAssertionException(e.getMessage())
          .parameter(QP_CATEGORY_MATCH, value.get()).badRequest();
    }
  }

  /** Parses repeatable or comma-separated vocabulary acronyms or source-system tokens (max 20). */
  static List<String> parseTermTokens(String paramName, @Nullable List<String> values) throws CedarException {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    LinkedHashSet<String> tokens = new LinkedHashSet<>();
    for (String value : values) {
      for (String raw : (value == null ? "" : value).split(",", -1)) {
        String token = raw.trim();
        if (!TERM_TOKEN.matcher(token).matches()) {
          throw new CedarAssertionException("Invalid value '" + token + "' for " + paramName + ".")
              .parameter(paramName, value == null ? "" : value).badRequest();
        }
        tokens.add(token);
      }
    }
    if (tokens.size() > MAX_MULTI_VALUES) {
      throw new CedarAssertionException("At most " + MAX_MULTI_VALUES + " values can be passed in " + paramName + ".")
          .parameter(paramName, String.join(",", tokens)).badRequest();
    }
    return List.copyOf(tokens);
  }

  /** Parses repeatable or comma-separated {@code rule_kind} values against {@link PossibleValues#RULE_KINDS}. */
  static List<String> parseRuleKinds(@Nullable List<String> values) throws CedarException {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    LinkedHashSet<String> kinds = new LinkedHashSet<>();
    for (String value : values) {
      for (String raw : (value == null ? "" : value).split(",", -1)) {
        String kind = raw.trim();
        if (!PossibleValues.RULE_KINDS.contains(kind)) {
          throw new CedarAssertionException("Unknown rule_kind '" + kind + "'. Allowed values are: "
              + String.join(", ", PossibleValues.RULE_KINDS.stream().sorted().toList()) + ".")
              .parameter(QP_RULE_KIND, value == null ? "" : value).badRequest();
        }
        kinds.add(kind);
      }
    }
    return List.copyOf(kinds);
  }

  /** Resolves and validates an optional {@code folder_id} (UUID, {@code folders/<uuid>}, or full folder IRI). */
  static @Nullable String parseFolderId(Optional<String> value, Function<String, String> resolver) throws CedarException {
    if (value == null || value.isEmpty()) {
      return null;
    }
    String raw = value.get();
    try {
      String resolved = resolver.apply(raw);
      if (!PagedSortedTypedQuery.isWebAddress(resolved)) {
        throw new CedarAssertionException("Invalid folder_id: '" + raw + "'.")
            .parameter(QP_FOLDER_ID, raw).badRequest();
      }
      return resolved;
    } catch (UnresolvableIdentifierException e) {
      throw new CedarAssertionException(e.getMessage())
          .parameter(QP_FOLDER_ID, raw).badRequest();
    }
  }

  /** Parses a strict boolean string ({@code true} or {@code false}, case-insensitive) for {@code is_open}. */
  static Optional<Boolean> parseIsOpen(Optional<String> value) throws CedarException {
    if (value == null || value.isEmpty()) {
      return Optional.empty();
    }
    String raw = value.get();
    if ("true".equalsIgnoreCase(raw)) {
      return Optional.of(Boolean.TRUE);
    }
    if ("false".equalsIgnoreCase(raw)) {
      return Optional.of(Boolean.FALSE);
    }
    throw new CedarAssertionException("The query parameter " + QP_IS_OPEN + " must be true or false")
        .parameter(QP_IS_OPEN, raw).badRequest();
  }

  /**
   * The datatypes a request filters value constraints by, from every value of the parameter, each of which may list
   * several separated by commas, in order and without repeats. A blank or malformed datatype is refused rather than
   * read as no filter.
   */
  static List<String> datatypes(@Nullable List<String> values) throws CedarException {
    if (values == null || values.isEmpty()) {
      return List.of();
    }
    LinkedHashSet<String> datatypes = new LinkedHashSet<>();
    for (String value : values) {
      for (String token : (value == null ? "" : value).split(",", -1)) {
        String datatype = token.trim();
        if (!DATATYPE.matcher(datatype).matches()) {
          throw new CedarAssertionException("Each datatype is 'iri' or a prefixed name such as 'xsd:string', not '"
              + datatype + "'").parameter(QP_DATATYPE, value == null ? "" : value).badRequest();
        }
        datatypes.add(datatype);
      }
    }
    if (datatypes.size() > MAX_DATATYPES) {
      throw new CedarAssertionException("At most " + MAX_DATATYPES + " datatypes can be filtered by")
          .parameter(QP_DATATYPE, String.join(",", datatypes)).badRequest();
    }
    return List.copyOf(datatypes);
  }

  /**
   * Parses and validates exact ({@code value_count}) or inclusive range ({@code min_values}/{@code max_values})
   * cardinality bounds on indexed possible values.
   */
  static Optional<ValueCountFilter> valueCountFilter(Optional<Integer> valueCount, Optional<Integer> minValues,
                                                     Optional<Integer> maxValues) throws CedarException {
    if (valueCount.isEmpty() && minValues.isEmpty() && maxValues.isEmpty()) {
      return Optional.empty();
    }
    if (valueCount.isPresent() && (minValues.isPresent() || maxValues.isPresent())) {
      throw new CedarAssertionException("Specify value_count or min_values/max_values, not both.")
          .parameter(QP_VALUE_COUNT, valueCount.get().toString()).badRequest();
    }
    if (valueCount.isPresent()) {
      int exact = valueCount.get();
      if (exact < 1) {
        throw new CedarAssertionException("value_count must be an integer >= 1.")
            .parameter(QP_VALUE_COUNT, Integer.toString(exact)).badRequest();
      }
      return Optional.of(ValueCountFilter.exact(exact));
    }
    Integer min = minValues.orElse(null);
    Integer max = maxValues.orElse(null);
    if (min != null && min < 1) {
      throw new CedarAssertionException("min_values must be an integer >= 1.")
          .parameter(QP_MIN_VALUES, min.toString()).badRequest();
    }
    if (max != null && max < 1) {
      throw new CedarAssertionException("max_values must be an integer >= 1.")
          .parameter(QP_MAX_VALUES, max.toString()).badRequest();
    }
    if (min != null && max != null && min > max) {
      throw new CedarAssertionException("min_values must not exceed max_values.")
          .parameter(QP_MIN_VALUES, min.toString()).badRequest();
    }
    return Optional.of(new ValueCountFilter(min, max));
  }

  /** How many times an offset page is asked for again after removing documents of deleted resources. */
  private static final int ORPHAN_REPAIR_PASSES = 2;

  /**
   * True only for plain sharing-root browsing ({@code sharing=shared-with-me} or
   * {@code sharing=shared-with-everybody} with {@code q} absent and no content/advanced filters).
   * Basic listing toolbar parameters ({@code resource_types}, {@code version}, {@code publication_status},
   * {@code modified_*}, {@code sort}, {@code limit}, {@code offset}, {@code continuation}) stay in
   * sharing-root mode; adding {@code q} (including {@code q=*}) or any content/advanced filter switches
   * to descendant search across shared folders.
   */
  static boolean isDirectSharingOnly(SearchSharingFilter sharing,
                                     @Nullable String queryString,
                                     Set<SearchQueryField> qFields,
                                     List<String> categoryIds,
                                     List<String> datatypes,
                                     Optional<ValueCountFilter> valueCount,
                                     List<String> termSources,
                                     List<String> sourceSystems,
                                     List<String> ruleKinds,
                                     VersionRangeFilter versionRange,
                                     ModifiedDateRange created,
                                     List<String> ownedBy,
                                     List<String> createdBy,
                                     @Nullable String folderId,
                                     @Nullable Boolean isOpen,
                                     @Nullable String isBasedOn,
                                     List<BooleanAnswerFilter> answers) {
    return (sharing == SearchSharingFilter.SHARED_WITH_ME
        || sharing == SearchSharingFilter.SHARED_WITH_EVERYBODY)
        && queryString == null
        && qFields.isEmpty()
        && categoryIds.isEmpty()
        && datatypes.isEmpty()
        && valueCount.isEmpty()
        && termSources.isEmpty()
        && sourceSystems.isEmpty()
        && ruleKinds.isEmpty()
        && versionRange.isUnbounded()
        && created.isUnbounded()
        && ownedBy.isEmpty()
        && createdBy.isEmpty()
        && folderId == null
        && isOpen == null
        && isBasedOn == null
        && answers.isEmpty();
  }

  /**
   * What the user owns inside folders they cannot open, for a listing or search of what is shared with them.
   * Plain browsing takes only direct roots; searching and filtering include owned descendants below them.
   */
  private List<String> ownedElsewhere(CedarRequestContext c, SearchSharingFilter sharing,
                                      boolean directSharingOnly) {
    if (sharing != SearchSharingFilter.SHARED_WITH_ME) {
      return List.of();
    }
    FolderServiceSession folders = dataServices.getFolderServiceSession(c);
    return directSharingOnly ? folders.ownedElsewhereRootIds() : folders.ownedElsewhereIds();
  }

  /**
   * Verifies live {@link ResourceCapability#READ_RESOURCE} authority on the requested {@code folder_id}
   * (respecting {@link CedarPermission#READ_NOT_READABLE_NODE}). Returns {@code false} for both missing
   * and unreadable folders so callers cannot distinguish between them.
   */
  private boolean canReadFolder(CedarRequestContext c, String folderId) {
    CedarFolderId fid = CedarFolderId.build(folderId);
    var access = dataServices.getResourcePermissionServiceSession(c)
        .getResourceAccess(List.of(fid))
        .get(fid.getId());
    if (access == null || access.context().resourceType() != CedarResourceType.FOLDER) {
      return false;
    }
    return ResourceCapabilityPolicy
        .evaluate(access.authority(), access.context(), c.requireCedarUser())
        .contains(ResourceCapability.READ_RESOURCE);
  }

  /** Builds an empty search envelope matching {@link org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService}. */
  private FolderServerNodeListResponse emptyIndexedResponse(CedarRequestContext c,
                                                            @Nullable String query,
                                                            @Nullable String id,
                                                            List<CedarResourceType> resourceTypeList,
                                                            ResourceVersionFilter version,
                                                            ResourcePublicationStatusFilter publicationStatus,
                                                            List<String> sortList,
                                                            int limit,
                                                            long currentOffset,
                                                            NodeListQueryType nlqt,
                                                            SearchFilters filters) {
    FolderServerNodeListResponse response = new FolderServerNodeListResponse();
    response.setTotalCount(0);
    response.setCurrentOffset(currentOffset);
    response.setResources(List.of());
    response.setNodeListQueryType(nlqt);

    String singleCategoryId = filters.singleCategoryId();
    NodeListRequest req = new NodeListRequest();
    req.setResourceTypes(resourceTypeList);
    req.setVersion(version);
    req.setPublicationStatus(publicationStatus);
    req.setCategoryId(singleCategoryId);
    req.setIsBasedOn(filters.isBasedOn());
    req.setModified(filters.modified());
    req.setCreated(filters.created());
    if (singleCategoryId != null) {
      CedarCategoryId cid = CedarCategoryId.build(singleCategoryId);
      CategoryServiceSession categorySession = dataServices.getCategoryServiceSession(c);
      List<FolderServerCategoryExtract> categoryPath = categorySession.getCategoryPath(cid);
      if (categoryPath != null && !categoryPath.isEmpty()) {
        response.setCategoryName(categoryPath.getLast().getName());
        response.setCategoryPath(categoryPath);
      }
    }
    req.setLimit(limit);
    req.setOffset((int) Math.min(currentOffset, Integer.MAX_VALUE));
    req.setSort(sortList);
    req.setQ(query);
    req.setId(id);
    response.setRequest(req);
    return response;
  }

  /**
   * An index projection can outlive a grant even without a retained search snapshot, and a document
   * can outlive its resource. A hit whose resource the graph no longer holds is removed from the
   * index rather than only hidden, so the next search neither counts nor pages over it. Answers
   * whether any was removed. One graph read resolves existence, effective authority, sharing,
   * inherited openness and the resource facts needed for capability evaluation for the entire page,
   * including administrative readers.
   */
  private boolean authorizeIndexedHits(CedarRequestContext c, FolderServerNodeListResponse r,
                                       boolean adjustSinglePageTotal)
      throws CedarProcessingException {
    try (var phase = SearchPhaseEvent.start("authorize", r.getResources().size())) {
      int rawHits = r.getResources().size();
      if (rawHits == 0) {
        return false;
      }
      ResourcePermissionServiceSession permissions = dataServices.getResourcePermissionServiceSession(c);
      var accessById = permissions.getResourceAccess(r.getResources().stream()
          .map(FolderServerResourceExtract::getResourceId).toList());
      List<FolderServerResourceExtract> authorized = new ArrayList<>();
      boolean removedOrphans = false;
      int denied = 0;
      for (FolderServerResourceExtract resource : r.getResources()) {
        var access = accessById.get(resource.getId());
        if (access == null) {
          removeIndexDocument(resource.getResourceId());
          removedOrphans = true;
          continue;
        }
        if (ResourceCapabilityPolicy
            .evaluate(access.authority(), access.context(), c.getCedarUser())
            .contains(ResourceCapability.READ_RESOURCE)) {
          PathInfoBuilder.addCurrentUserPermissions(access.authority(), resource);
          resource.setIsShared(access.shared());
          resource.setIsOpenImplicitly(access.openThroughAFolder());
          authorized.add(resource);
        } else {
          denied++;
        }
      }
      r.setResources(authorized);
      // When every matching hit in the index fit on this first offset page, the post-authorization
      // size is the exact true total even if a stale grant was filtered out.
      if (adjustSinglePageTotal && !removedOrphans && denied > 0
          && r.getCurrentOffset() == 0 && rawHits == r.getTotalCount()) {
        r.setTotalCount(authorized.size());
      }
      return removedOrphans;
    }
  }

  private FolderServerNodeListResponse performGraphDbSearch(CedarRequestContext c,
                                                            PagedSortedTypedSearchQuery pagedSearchQuery,
                                                            NodeListQueryType nlqt,
                                                            @Nullable String q,
                                                            @Nullable String id,
                                                            ResourceVersionFilter version,
                                                            ResourcePublicationStatusFilter publicationStatus,
                                                            SearchSharingFilter sharing,
                                                            @Nullable String mode,
                                                            List<String> sortList,
                                                            int limit,
                                                            int offset,
                                                            ModifiedDateRange created,
                                                            List<String> categoryIds) throws CedarException {
    ModifiedDateRange modified = pagedSearchQuery.getModified();
    List<CedarResourceType> resourceTypeList = pagedSearchQuery.getResourceTypeList();

    FolderServerNodeListResponse r = new FolderServerNodeListResponse();

    NodeListRequest req = new NodeListRequest();
    req.setResourceTypes(resourceTypeList);
    req.setModified(modified);
    req.setCreated(created);
    req.setVersion(version);
    req.setPublicationStatus(publicationStatus);
    req.setLimit(limit);
    req.setOffset(offset);
    req.setSort(sortList);
    req.setQ(q);
    req.setId(id);
    req.setMode(mode);

    r.setRequest(req);
    r.setNodeListQueryType(nlqt);

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);

    List<FolderServerResourceExtract> resources;
    long total;

    if (nlqt == NodeListQueryType.VIEW_SPECIAL_FOLDERS) {
      // Folders have no category and no publication status, so none is listed when either is asked for.
      boolean includesFolders = resourceTypeList.contains(CedarResourceType.FOLDER)
          && categoryIds.isEmpty()
          && publicationStatus == ResourcePublicationStatusFilter.ALL;
      resources = includesFolders ? folderSession.viewSpecialFolders(limit, offset, sortList, modified) : List.of();
      total = includesFolders ? folderSession.viewSpecialFoldersCount(modified) : 0;
    } else if (nlqt == NodeListQueryType.SEARCH_ID) {
      // The query type is detected from a present id.
      if (id == null) {
        throw new IllegalStateException("An identifier search names no identifier");
      }
      resources = new ArrayList<>();
      FileSystemResource foundNode = null;
      FolderServerResourceExtract found = null;
      FolderServerArtifact resourceById = folderSession.findArtifactById(CedarUntypedArtifactId.build(id));
      if (resourceById != null) {
        foundNode = resourceById;
        found = FolderServerResourceExtract.fromNode(resourceById);
      } else {
        FolderServerFolder folderById = folderSession.findFolderById(CedarFolderId.build(id));
        if (folderById != null) {
          foundNode = folderById;
          found = FolderServerResourceExtract.fromNode(folderById);
        }
      }
      if (found != null && foundNode != null) {
        FolderServerResourceExtract visible = readableOrRedacted(c, permissionSession, found);
        if (visible != null && resourceTypeList.contains(visible.getType())
            && matchesIdFilters(c, folderSession, permissionSession, foundNode, visible,
                modified, publicationStatus, version, sharing)) {
          resources.add(visible);
        }
      }
      total = resources.size();
      if (offset > 0) resources.clear();
    } else {
      throw new CedarProcessingException("Search type not supported!")
          .parameter("resolvedSearchType", nlqt.getValue());
    }

    var accessById = permissionSession.getResourceAccess(resources.stream()
        .filter(FolderServerResourceExtract::isActiveUserCanRead)
        .map(FolderServerResourceExtract::getResourceId).toList());
    for (FolderServerResourceExtract resourceExtract : resources) {
      // A redacted entry carries its identifier and its type and nothing else. Reading its parent folder
      // to label it would report which folder holds a resource the caller may not read.
      if (resourceExtract.isActiveUserCanRead() && !resourceExtract.getType().equals(CedarResourceType.FOLDER)) {
        FolderServerFolder parentFolder = folderSession.getParentFolder(CedarUntypedArtifactId.build(resourceExtract.getId()));
        TrustedByUtil.decorateWithTrustedBy(resourceExtract, parentFolder, cedarConfig.getTrustedFolders().getFoldersMap());
      }
      // What the user may do with each entry, as a folder listing and the details report it.
      if (resourceExtract.isActiveUserCanRead()) {
        var access = accessById.get(resourceExtract.getId());
        PathInfoBuilder.addCurrentUserPermissions(
            access == null ? new ResourceAuthority(null, false) : access.authority(), resourceExtract);
        resourceExtract.setIsShared(access != null && access.shared());
        resourceExtract.setIsOpenImplicitly(access != null && access.openThroughAFolder());
      }
    }

    r.setTotalCount(total);
    r.setCurrentOffset(offset);
    r.setResources(resources);

    return r;
  }

  /**
   * Applies active {@code modified}, {@code publication_status}, {@code version}, and {@code sharing}
   * filters to a single {@code ?id=} lookup. Protected metadata is never consulted for a redacted stub:
   * whenever any metadata or sharing filter is active, an unreadable stub is dropped without inspecting
   * its hidden properties.
   */
  private boolean matchesIdFilters(CedarRequestContext c,
                                   FolderServiceSession folderSession,
                                   ResourcePermissionServiceSession permissionSession,
                                   FileSystemResource node,
                                   FolderServerResourceExtract visible,
                                   ModifiedDateRange modified,
                                   ResourcePublicationStatusFilter publicationStatus,
                                   ResourceVersionFilter version,
                                   SearchSharingFilter sharing) {
    if (!modified.isUnbounded()) {
      if (!visible.isActiveUserCanRead() || visible.getLastUpdatedOn() == null
          || !modified.contains(java.time.OffsetDateTime.parse(visible.getLastUpdatedOn().toString())
              .toInstant().toEpochMilli())) {
        return false;
      }
    }
    if (publicationStatus != ResourcePublicationStatusFilter.ALL) {
      if (!visible.isActiveUserCanRead()
          || !(visible instanceof FolderServerSchemaArtifactExtract schema)
          || schema.getPublicationStatus() == null
          || !publicationStatus.getValue().equals(schema.getPublicationStatus().getValue())) {
        return false;
      }
    }
    if (version != ResourceVersionFilter.ALL) {
      if (!visible.isActiveUserCanRead()) {
        return false;
      }
      if (visible instanceof FolderServerSchemaArtifactExtract schema) {
        if (version == ResourceVersionFilter.LATEST && !Boolean.TRUE.equals(schema.isLatestVersion())) {
          return false;
        }
        if (version == ResourceVersionFilter.LATEST_BY_STATUS
            && !Boolean.TRUE.equals(schema.isLatestPublishedVersion())
            && !Boolean.TRUE.equals(schema.isLatestDraftVersion())) {
          return false;
        }
      }
    }
    if (sharing != SearchSharingFilter.ALL) {
      if (!visible.isActiveUserCanRead()) {
        return false;
      }
      String userId = c.requireCedarUser().getId();
      if (sharing == SearchSharingFilter.OWNED_BY_ME) {
        return userId.equals(visible.getOwnedBy());
      }
      var perms = permissionSession.getResourceMaterializedPermission(node);
      if (perms == null) {
        return false;
      }
      if (sharing == SearchSharingFilter.SHARED_WITH_EVERYBODY) {
        return perms.getEverybodyPermission() == NodeSharePermission.READ
            || perms.getEverybodyPermission() == NodeSharePermission.WRITE;
      }
      if (sharing == SearchSharingFilter.SHARED_WITH_ME) {
        return perms.getUserRoles().containsKey(userId)
            && (!userId.equals(visible.getOwnedBy()) || folderSession.ownedElsewhereIds().contains(visible.getId()));
      }
    }
    return true;
  }

  /**
   * The extract as it stands when the active user may read the resource, and reduced to its identifier
   * and type when they may not.
   *
   * <p>Every other search served here filters unreadable resources inside its query, so one never
   * reaches this level. A lookup by identifier has nothing to filter: the caller supplied the
   * identifier, and one identifier resolves to one resource. So an unreadable resource is redacted
   * instead of dropped, which reports it as one the active user cannot read and carries none of its
   * name, description, provenance or timestamps. A resource type that cannot be redacted answers null
   * and is dropped by the caller.
   *
   * <p>{@link CedarPermission#READ_NOT_READABLE_NODE} reads everything, exactly as it turns the
   * permission conditions off for every other search served here.
   */
  private @Nullable FolderServerResourceExtract readableOrRedacted(CedarRequestContext c,
                                                                   ResourcePermissionServiceSession permissionSession,
                                                                   FolderServerResourceExtract extract) {
    if (c.requireCedarUser().has(CedarPermission.READ_NOT_READABLE_NODE)) {
      return extract;
    }
    if (permissionSession.userHasCapability(extract.getResourceId(),
        ResourceCapability.READ_RESOURCE)) {
      return extract;
    }
    return FolderServerResourceExtract.anonymous(extract);
  }
}
