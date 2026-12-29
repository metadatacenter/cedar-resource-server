package org.metadatacenter.cedar.resource.resources;

import org.jspecify.annotations.Nullable;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Response;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.bridge.PathInfoBuilder;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.exception.CedarProcessingException;
import org.metadatacenter.id.CedarFolderId;
import org.metadatacenter.id.CedarTemplateId;
import org.metadatacenter.id.CedarUntypedArtifactId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.folderserver.basic.FolderServerArtifact;
import org.metadatacenter.model.folderserver.basic.FolderServerFolder;
import org.metadatacenter.model.folderserver.extract.FolderServerResourceExtract;
import org.metadatacenter.model.folderserver.extract.FolderServerValueConstraintExtract;
import org.metadatacenter.model.request.ModifiedDateRange;
import org.metadatacenter.model.request.NodeListQueryType;
import org.metadatacenter.model.request.NodeListQueryTypeDetector;
import org.metadatacenter.model.request.NodeListRequest;
import org.metadatacenter.model.request.SearchSharingFilter;
import org.metadatacenter.model.response.FolderServerNodeListResponse;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.rest.exception.CedarAssertionException;
import org.metadatacenter.server.FolderServiceSession;
import org.metadatacenter.server.ResourcePermissionServiceSession;
import org.metadatacenter.server.cache.user.ProvenanceNameUtil;
import org.metadatacenter.server.search.elasticsearch.service.DeepSearchPageResponse;
import org.metadatacenter.server.search.elasticsearch.worker.BooleanAnswerFilter;
import org.metadatacenter.server.search.elasticsearch.worker.ValueCountFilter;
import org.metadatacenter.server.search.util.SearchPhaseEvent;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.permission.resource.ResourceAuthority;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapability;
import org.metadatacenter.server.security.model.permission.resource.ResourceCapabilityPolicy;
import org.metadatacenter.server.security.model.user.ResourcePublicationStatusFilter;
import org.metadatacenter.server.security.model.user.ResourceVersionFilter;
import org.metadatacenter.util.TrustedByUtil;
import org.metadatacenter.util.http.CedarURIBuilder;
import org.metadatacenter.util.http.LinkHeaderUtil;
import org.metadatacenter.util.http.ModifiedDateQuery;
import org.metadatacenter.util.http.PagedSortedTypedSearchQuery;
import org.metadatacenter.util.http.SearchContinuation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.metadatacenter.constant.CedarQueryParameters.*;
import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

public abstract class AbstractSearchResource extends AbstractResourceServerResource {

  private static final Logger log = LoggerFactory.getLogger(AbstractSearchResource.class);
  protected static final String QP_BOOLEAN_PATH = "boolean_path";
  protected static final String QP_BOOLEAN_ANSWER = "boolean_answer";
  /** Keeps only value constraints of the given datatypes, one or several separated by commas. */
  protected static final String QP_DATATYPE = "datatype";
  /** Keeps only value constraints and fields with exactly this many indexed answers. */
  protected static final String QP_VALUE_COUNT = "value_count";
  /** Keeps only value constraints and fields with at least this many indexed answers. */
  protected static final String QP_MIN_VALUES = "min_values";
  /** Keeps only value constraints and fields with at most this many indexed answers. */
  protected static final String QP_MAX_VALUES = "max_values";
  static final String QUERY_DESCRIPTION =
      "Search query. Plain words are looked up in names, descriptions and versions. 'field:value' "
          + "searches the fields of artifacts by name and value. '[pv]answer' finds value constraints "
          + "and fields whose listed or locally expanded (<= 1,000 terms) answers match the word, phrase, "
          + "code/CURIE, IRI or synonym, and '[pv]=answer' matches an exact whole answer, code/CURIE or IRI. "
          + "Quoted phrases, the wildcards * and ?, AND, OR, NOT and parentheses are supported.";

  static final String DATATYPE_DESCRIPTION = "Value-constraint datatypes as comma separated values, such as "
      + "'xsd:string' or 'iri,xsd:decimal'. When passed, only value constraints whose datatype is one of them are "
      + "returned, counted before paging. A value constraint indexed before its datatype was recorded matches none "
      + "until it is indexed again. It can not be combined with 'id', 'is_based_on' or 'mode'.";
  static final String VALUE_COUNT_DESCRIPTION = "Exact number of indexed answers (>= 1) a value constraint or field "
      + "must hold, counted before paging. Useful with '[pv]=' to find exact value sets (for example 'value_count=2' "
      + "with '[pv]=Yes AND [pv]=No'). Can not be combined with 'min_values', 'max_values', 'id', 'is_based_on' or 'mode'.";
  static final String MIN_VALUES_DESCRIPTION = "Inclusive minimum number of indexed answers (>= 1) a value constraint "
      + "or field must hold, counted before paging. Can not be combined with 'value_count', 'id', 'is_based_on' or 'mode'.";
  static final String MAX_VALUES_DESCRIPTION = "Inclusive maximum number of indexed answers (>= 1) a value constraint "
      + "or field must hold, counted before paging. Can not be combined with 'value_count', 'id', 'is_based_on' or 'mode'.";
  private static final java.util.regex.Pattern DATATYPE =
      java.util.regex.Pattern.compile("iri|[A-Za-z][A-Za-z0-9_-]*:[A-Za-z][A-Za-z0-9_.-]*");
  private static final int MAX_DATATYPES = 20;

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

    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    id = id.map(linkedDataUtil::resolveResourceId);
    isBasedOnParam = isBasedOnParam.map(value -> linkedDataUtil.resolveResourceId(CedarResourceType.TEMPLATE, value));
    Optional<BooleanAnswerFilter> answer = Optional.empty();
    if (!booleanPaths.isEmpty() || !booleanAnswers.isEmpty()) {
      List<String> templates = uriInfo.getQueryParameters().get(QP_IS_BASED_ON);
      if (isBasedOnParam.isEmpty() || templates == null || templates.size() != 1
          || booleanPaths.size() != 1 || booleanAnswers.size() != 1) {
        throw new CedarAssertionException("Specify is_based_on, boolean_path and boolean_answer exactly once.").badRequest();
      }
      try {
        answer = Optional.of(new BooleanAnswerFilter(isBasedOnParam.get(), booleanPaths.get(0), booleanAnswers.get(0)));
      } catch (IllegalArgumentException e) {
        throw new CedarAssertionException(e.getMessage()).badRequest();
      }
    }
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
    NodeListQueryType nlqt = NodeListQueryTypeDetector.detect(q, id, isBasedOnParam, sharingParam, modeParam, categoryIdParam);
    SearchSharingFilter sharing;
    try {
      sharing = SearchSharingFilter.fromQuery(sharingParam.orElse(null));
    } catch (IllegalArgumentException e) {
      throw new CedarAssertionException(e.getMessage()).parameter(QP_SHARING, sharingParam.orElse("")).badRequest();
    }

    CedarURIBuilder builder = new CedarURIBuilder(uriInfo)
        .queryParam(QP_Q, q)
        .queryParam(QP_ID, id.map(linkedDataUtil::resourceRequestId))
        .queryParam(QP_RESOURCE_TYPES, resourceTypes)
        .queryParam(QP_VERSION, versionParam)
        .queryParam(QP_PUBLICATION_STATUS, publicationStatusParam)
        .queryParam(QP_IS_BASED_ON, isBasedOnParam.map(linkedDataUtil::resourceRequestId))
        .queryParam(QP_BOOLEAN_PATH, answer.map(BooleanAnswerFilter::path))
        .queryParam(QP_BOOLEAN_ANSWER, answer.map(BooleanAnswerFilter::state))
        .queryParam(QP_SORT, sortParam)
        .queryParam(QP_LIMIT, limitParam)
        .queryParam(QP_OFFSET, offsetParam)
        .queryParam(QP_SHARING, sharingParam)
        .queryParam(QP_MODE, modeParam)
        .queryParam(QP_CATEGORY_ID, categoryIdParam)
        // Continuation links add their own token. Graph-backed listings accept "start" but page by
        // offset, so copying that token here would make the next link ask for two pages at once.
        .queryParam(QP_DATATYPE, datatypes.isEmpty() ? Optional.empty() : Optional.of(String.join(",", datatypes)))
        .queryParam(QP_VALUE_COUNT, valueCountParam)
        .queryParam(QP_MIN_VALUES, minValuesParam)
        .queryParam(QP_MAX_VALUES, maxValuesParam);

    PagedSortedTypedSearchQuery pagedSearchQuery = new PagedSortedTypedSearchQuery(
        cedarConfig.getResourceRESTAPI().getPagination())
        .q(q)
        .id(id)
        .resourceTypes(resourceTypes)
        .version(versionParam)
        .publicationStatus(publicationStatusParam)
        .isBasedOn(isBasedOnParam)
        .categoryId(categoryIdParam)
        .mode(modeParam)
        .sharing(sharingParam)
        .sort(sortParam)
        .limit(limitParam)
        .offset(offsetParam);
    pagedSearchQuery.setModified(ModifiedDateQuery.parse(modifiedAfterParam, modifiedBeforeParam));
    pagedSearchQuery.queryParameters(uriInfo.getQueryParameters());
    pagedSearchQuery.validate();
    ModifiedDateRange modified = pagedSearchQuery.getModified();
    builder.queryParam(QP_MODIFIED_AFTER, Optional.ofNullable(modified.after()).map(ModifiedDateQuery::format));
    builder.queryParam(QP_MODIFIED_BEFORE, Optional.ofNullable(modified.before()).map(ModifiedDateQuery::format));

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
    String categoryId = pagedSearchQuery.getCategoryId();
    String mode = pagedSearchQuery.getMode();

    FolderServerNodeListResponse r;
    String absoluteUrl = builder.build().toString();

    // Only typed template searches, datatype filters and value-count filters use the index. Plain is_based_on keeps graph pagination.
    if (answer.isEmpty() && datatypes.isEmpty() && valueCount.isEmpty() && (nlqt == NodeListQueryType.VIEW_SHARED_WITH_ME || nlqt == NodeListQueryType.VIEW_SHARED_WITH_EVERYBODY ||
        nlqt == NodeListQueryType.VIEW_ALL || nlqt == NodeListQueryType.SEARCH_ID ||
        nlqt == NodeListQueryType.SEARCH_IS_BASED_ON || nlqt == NodeListQueryType.VIEW_SPECIAL_FOLDERS)) {

      if (continuationParam.isPresent() && !SearchContinuation.isStart(continuationParam.get())) {
        throw new CedarAssertionException("This graph-backed search uses offset pagination and cannot resume a continuation.")
            .badRequest();
      }
      r = performGraphDbSearch(c, pagedSearchQuery, nlqt, queryString, idString, version, publicationStatus, isBasedOn, mode, sortList, limit, offset);
      enrichValueConstraintDatatypes(r);

    } else {
      List<String> resourceTypeList = pagedSearchQuery.getResourceTypeAsStringList();
      // If sortParam was empty, set sortList to empty too instead of using the default sorting applied by the validator, to keep OpenSearch-generated ranking
      if (sortParam.isEmpty()) {
        sortList = new ArrayList<>();
      }
      // Only this branch reads the search index, and the three ways into it serve different depths.
      // The graph-backed branch above pages with SKIP and is bounded by none of them.
      if (continuationParam.isPresent()) {
        return continuationPage(c, pagedSearchQuery, continuationParam.get(), queryString, idString, resourceTypeList,
            version, publicationStatus, categoryId, sortList, limit, absoluteUrl, nlqt, sharing, answer, datatypes, valueCount);
      }
      if (searchDeep) pagedSearchQuery.validateDeepOffset();
      else pagedSearchQuery.validateShallowWindow(cedarConfig.getElasticsearchConfig().getMaxResultWindow());
      // A page that held documents of deleted resources has had them removed. Asked again, the index
      // fills the page and counts only what exists; a second pass is needed only when the index
      // held more orphans than one page could show.
      for (int pass = 0; ; pass++) {
        r = searchDeep
            ? nodeSearchingService().searchDeep(c, queryString, idString, resourceTypeList, version, publicationStatus,
                categoryId, sortList, limit, offset, absoluteUrl, modified, sharing, answer, datatypes, ownedElsewhere(c, sharing), valueCount)
            : nodeSearchingService().search(c, queryString, idString, resourceTypeList, version, publicationStatus,
                categoryId, sortList, limit, offset, absoluteUrl, modified, sharing, answer, datatypes, ownedElsewhere(c, sharing), valueCount);
        if (!authorizeIndexedHits(c, r) || pass == ORPHAN_REPAIR_PASSES) break;
        nodeIndexingService().refreshIndex();
      }
    }
    r.setNodeListQueryType(nlqt);
    r.setPaging(LinkHeaderUtil.getPagingLinkHeaders(absoluteUrl, r.getTotalCount(), limit, offset));
    ProvenanceNameUtil.addProvenanceDisplayNames(r);
    addOpenThroughAFolder(c, r);
    return Response.ok().entity(r).build();
  }

  /**
   * A page of a walk the caller drives. The first page is asked for by value, every page after it by
   * the token the previous one answered with, and the walk ends when a page comes back without one.
   */
  private Response continuationPage(CedarRequestContext c, PagedSortedTypedSearchQuery pagedSearchQuery,
                                    String continuationValue, @Nullable String queryString, @Nullable String idString,
                                    List<String> resourceTypeList, ResourceVersionFilter version,
                                    ResourcePublicationStatusFilter publicationStatus, @Nullable String categoryId,
                                    List<String> sortList, int limit, String absoluteUrl,
                                    NodeListQueryType nlqt, SearchSharingFilter sharing,
                                    Optional<BooleanAnswerFilter> answer, List<String> datatypes,
                                    Optional<ValueCountFilter> valueCount) throws CedarException {
    ModifiedDateRange modified = pagedSearchQuery.getModified();
    String userId = c.requireCedarUser().getId();
    String fingerprint = SearchContinuation.fingerprint(queryString, idString, resourceTypeList,
        pagedSearchQuery.getVersionAsString(), pagedSearchQuery.getPublicationStatusAsString(), categoryId, sortList, modified);
    if (sharing != SearchSharingFilter.ALL) fingerprint += "|sharing=" + sharing.value();
    // A continuation can only resume the walk it began, so the datatype and value-count filters are part of what it resumes.
    if (!datatypes.isEmpty()) fingerprint += "|datatype=" + String.join(",", datatypes);
    if (valueCount.isPresent()) {
      ValueCountFilter f = valueCount.get();
      fingerprint += "|valueCount=" + (f.minValues() == null ? "" : f.minValues())
          + ":" + (f.maxValues() == null ? "" : f.maxValues());
    }

    if (answer.isPresent()) {
      BooleanAnswerFilter filter = answer.get();
      fingerprint += "|boolean=" + SearchContinuation.fingerprint(filter.path(), filter.template(),
          List.of(filter.state()), pagedSearchQuery.getVersionAsString(),
          pagedSearchQuery.getPublicationStatusAsString(), null, List.of());
    }

    SearchContinuation current = SearchContinuation.isStart(continuationValue)
        ? null
        : SearchContinuation.decode(continuationValue, userId, fingerprint);

    DeepSearchPageResponse page = nodeSearchingService().searchDeepPage(c, queryString, idString, resourceTypeList,
        version, publicationStatus, categoryId, sortList, limit,
        current == null ? 0 : current.getRowsSeen(),
        current == null ? 0 : current.getTotalCount(),
        current == null ? null : current.getPointInTimeId(),
        current == null ? null : current.getSearchAfterValues(),
        absoluteUrl, modified, sharing, answer, datatypes, ownedElsewhere(c, sharing), valueCount);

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
    authorizeIndexedHits(c, r);
    r.setNodeListQueryType(nlqt);
    r.setPaging(LinkHeaderUtil.getContinuationLinkHeaders(absoluteUrl, limit, nextContinuation));
    ProvenanceNameUtil.addProvenanceDisplayNames(r);
    addOpenThroughAFolder(c, r);
    return Response.ok().entity(r).build();
  }

  /**
   * Projects the indexed datatype onto readable value-constraint rows returned by a graph-backed search view, in one
   * batch index read. Redacted unreadable entries are never enriched so no metadata of a private resource leaks.
   * A missing entry or unavailable index leaves the field unset rather than failing the view.
   */
  private void enrichValueConstraintDatatypes(FolderServerNodeListResponse response) {
    enrichValueConstraintDatatypes(response, ids -> nodeSearchingService().findDatatypesByIds(ids));
  }

  @FunctionalInterface
  interface DatatypeLookup {
    Map<String, String> find(List<String> ids) throws CedarException;
  }

  static void enrichValueConstraintDatatypes(FolderServerNodeListResponse response, DatatypeLookup lookup) {
    List<FolderServerValueConstraintExtract> missing = new ArrayList<>();
    for (FolderServerResourceExtract resource : response.getResources()) {
      if (resource instanceof FolderServerValueConstraintExtract vc
          && vc.isActiveUserCanRead()
          && vc.getDatatype() == null
          && vc.getId() != null) {
        missing.add(vc);
      }
    }
    if (missing.isEmpty()) {
      return;
    }
    try {
      List<String> ids = missing.stream().map(FolderServerValueConstraintExtract::getId).toList();
      Map<String, String> datatypes = lookup.find(ids);
      for (FolderServerValueConstraintExtract vc : missing) {
        String datatype = datatypes.get(vc.getId());
        if (datatype != null) {
          vc.setDatatype(datatype);
        }
      }
    } catch (RuntimeException | CedarException e) {
      log.debug("Could not project value-constraint datatypes onto graph-backed search page: {}", e.getMessage());
    }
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
    java.util.LinkedHashSet<String> datatypes = new java.util.LinkedHashSet<>();
    for (String value : values) {
      for (String token : (value == null ? "" : value).split(",", -1)) {
        String datatype = token.trim();
        if (!DATATYPE.matcher(datatype).matches()) {
          throw new CedarAssertionException("Each datatype is 'iri' or a prefixed name such as 'xsd:string', not '"
              + datatype + "'").parameter(QP_DATATYPE, value).badRequest();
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
   * What the user owns inside folders they cannot open, for a search of what is shared with them. Shared with Me
   * lists it, and the index does not record it.
   */
  private List<String> ownedElsewhere(CedarRequestContext c, SearchSharingFilter sharing) {
    return sharing == SearchSharingFilter.SHARED_WITH_ME
        ? dataServices.getFolderServiceSession(c).ownedElsewhereIds()
        : List.of();
  }

  /**
   * An index projection can outlive a grant even without a retained search snapshot, and a document
   * can outlive its resource. A hit whose resource the graph no longer holds is removed from the
   * index rather than only hidden, so the next search neither counts nor pages over it. Answers
   * whether any was removed. One graph read resolves existence, effective authority and the resource
   * facts needed for capability evaluation for the entire page, including administrative readers.
   */
  private boolean authorizeIndexedHits(CedarRequestContext c, FolderServerNodeListResponse r)
      throws CedarProcessingException {
    try (var phase = SearchPhaseEvent.start("authorize", r.getResources().size())) {
      ResourcePermissionServiceSession permissions = dataServices.getResourcePermissionServiceSession(c);
      var accessById = permissions.getResourceAccess(r.getResources().stream()
          .map(FolderServerResourceExtract::getResourceId).toList());
      List<FolderServerResourceExtract> authorized = new ArrayList<>();
      boolean removedOrphans = false;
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
          authorized.add(resource);
        }
      }
      r.setResources(authorized);
      return removedOrphans;
    }
  }

  /**
   * Whether each result sits inside an open folder, which OpenView then serves. A folder listing reads
   * this from the path above its entries. The index records a resource's parent and nothing about the
   * folders above it, so one graph query answers it for the whole page. A redacted entry is left
   * alone, because the answer would say something about where it is.
   */
  private void addOpenThroughAFolder(CedarRequestContext c, FolderServerNodeListResponse r) {
    try (var phase = SearchPhaseEvent.start("open-folders", r.getResources().size())) {
      List<? extends FolderServerResourceExtract> readable = r.getResources().stream()
          .filter(FolderServerResourceExtract::isActiveUserCanRead)
          .toList();
      Set<String> open = dataServices.getFolderServiceSession(c).findResourcesOpenThroughAFolder(
          readable.stream().map(FolderServerResourceExtract::getId).toList());
      for (FolderServerResourceExtract resource : readable) {
        resource.setIsOpenImplicitly(open.contains(resource.getId()));
      }
    }
  }

  private FolderServerNodeListResponse performGraphDbSearch(CedarRequestContext c,
                                                            PagedSortedTypedSearchQuery pagedSearchQuery,
                                                            NodeListQueryType nlqt,
                                                            @Nullable String q,
                                                            @Nullable String id,
                                                            ResourceVersionFilter version,
                                                            ResourcePublicationStatusFilter publicationStatus,
                                                            @Nullable String isBasedOn,
                                                            @Nullable String mode,
                                                            List<String> sortList,
                                                            int limit,
                                                            int offset) throws CedarException {
    ModifiedDateRange modified = pagedSearchQuery.getModified();
    List<CedarResourceType> resourceTypeList = pagedSearchQuery.getResourceTypeList();

    FolderServerNodeListResponse r = new FolderServerNodeListResponse();

    NodeListRequest req = new NodeListRequest();
    req.setResourceTypes(resourceTypeList);
    req.setModified(modified);
    req.setVersion(version);
    req.setPublicationStatus(publicationStatus);
    req.setLimit(limit);
    req.setOffset(offset);
    req.setSort(sortList);
    req.setQ(q);
    req.setId(id);
    req.setIsBasedOn(isBasedOn);
    req.setMode(mode);

    r.setRequest(req);

    r.setNodeListQueryType(nlqt);

    FolderServiceSession folderSession = dataServices.getFolderServiceSession(c);
    ResourcePermissionServiceSession permissionSession = dataServices.getResourcePermissionServiceSession(c);

    List<FolderServerResourceExtract> resources;
    long total;

    if (nlqt == NodeListQueryType.VIEW_SHARED_WITH_ME) {
      resources = folderSession.viewSharedWithMe(resourceTypeList, version, publicationStatus, limit, offset, sortList, modified);
      total = folderSession.viewSharedWithMeCount(resourceTypeList, version, publicationStatus, modified);
    } else if (nlqt == NodeListQueryType.VIEW_SHARED_WITH_EVERYBODY) {
      resources = folderSession.viewSharedWithEverybody(resourceTypeList, version, publicationStatus, limit, offset, sortList, modified);
      total = folderSession.viewSharedWithEverybodyCount(resourceTypeList, version, publicationStatus, modified);
    } else if (nlqt == NodeListQueryType.VIEW_ALL) {
      resources = folderSession.viewAll(resourceTypeList, version, publicationStatus, limit, offset, sortList, modified);
      total = folderSession.viewAllCount(resourceTypeList, version, publicationStatus, modified);
    } else if (nlqt == NodeListQueryType.VIEW_SPECIAL_FOLDERS) {
      // Folders have no category, so none is listed when one is asked for.
      boolean includesFolders = resourceTypeList.contains(CedarResourceType.FOLDER) && pagedSearchQuery.getCategoryId() == null;
      resources = includesFolders ? folderSession.viewSpecialFolders(limit, offset, sortList, modified) : List.of();
      total = includesFolders ? folderSession.viewSpecialFoldersCount(modified) : 0;
    } else if (nlqt == NodeListQueryType.SEARCH_IS_BASED_ON) {
      // The query type is detected from a present isBasedOn.
      if (isBasedOn == null) {
        throw new IllegalStateException("An is-based-on search names no template");
      }
      resources = folderSession.searchIsBasedOn(resourceTypeList, CedarTemplateId.build(isBasedOn), limit, offset, sortList, modified);
      total = folderSession.searchIsBasedOnCount(resourceTypeList, CedarTemplateId.build(isBasedOn), modified);
    } else if (nlqt == NodeListQueryType.SEARCH_ID) {
      // The query type is detected from a present id.
      if (id == null) {
        throw new IllegalStateException("An identifier search names no identifier");
      }
      resources = new ArrayList<>();
      FolderServerResourceExtract found = null;
      FolderServerArtifact resourceById = folderSession.findArtifactById(CedarUntypedArtifactId.build(id));
      if (resourceById != null) {
        found = FolderServerResourceExtract.fromNode(resourceById);
      } else {
        FolderServerFolder folderById = folderSession.findFolderById(CedarFolderId.build(id));
        if (folderById != null) {
          found = FolderServerResourceExtract.fromNode(folderById);
        }
      }
      if (found != null) {
        FolderServerResourceExtract visible = readableOrRedacted(c, permissionSession, found);
        if (visible != null && resourceTypeList.contains(visible.getType())
            && (modified.isUnbounded() || (visible.isActiveUserCanRead() && visible.getLastUpdatedOn() != null
                && modified.contains(java.time.Instant.parse(visible.getLastUpdatedOn().toString()).toEpochMilli())))) {
          resources.add(visible);
        }
      }
      total = resources.size();
      if (offset > 0) resources.clear();
    } else {
      throw new CedarProcessingException("Search type not supported!")
          .parameter("resolvedSearchType", nlqt.getValue());
    }

    // Add "trustedBy" information to artifacts. An alternative that would provide better performance would be to
    // get the parentFolderId directly from Neo4j, instead of executing this extra loop to add it at this level.
    // TODO Try to optimize more. In case of a folder (VIEW_SPECIAL_FOLDERS) the parent can be retrieved directly
    // Maybe - just maybe - storing the parent folderId on the Neo4j node and in the search index doc is not a bad idea?
    // Then it could be checked directly, without reading in the parent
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
      // What the user may do with each entry, as a folder listing and the details report it. Without it
      // a shared-with-me view offered no action at all, not even opening the resource.
      if (resourceExtract.isActiveUserCanRead()) {
        var access = accessById.get(resourceExtract.getId());
        PathInfoBuilder.addCurrentUserPermissions(
            access == null ? new ResourceAuthority(null, false) : access.authority(), resourceExtract);
        resourceExtract.setIsShared(access != null && access.shared());
      }
    }

    r.setTotalCount(total);
    r.setCurrentOffset(offset);

    r.setResources(resources);

    return r;
  }

  /**
   * The extract as it stands when the active user may read the resource, and reduced to its identifier
   * and type when they may not.
   *
   * <p>Every other search served here filters unreadable resources inside its Cypher, so one never
   * reaches this level. A lookup by identifier has nothing to filter: the caller supplied the
   * identifier, and one identifier resolves to one resource. So an unreadable resource is redacted
   * instead of dropped, which reports it as one the active user cannot read and carries none of its
   * name, description, provenance or timestamps. A resource type that cannot be redacted answers null
   * and is dropped by the caller.
   *
   * <p>{@link CedarPermission#READ_NOT_READABLE_NODE} reads everything, exactly as it turns the Cypher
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
