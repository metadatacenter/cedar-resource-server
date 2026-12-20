package org.metadatacenter.cedar.resource.util;

import org.metadatacenter.util.json.JsonMapper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.metadatacenter.artifacts.model.core.fields.constraints.VersionSpec;
import org.metadatacenter.artifacts.util.ControlledTermVersionFreezer;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A {@link ControlledTermVersionFreezer.VersionResolver} that calls the terminology server's
 * resolve-current endpoints so {@link org.metadatacenter.artifacts.util.TemplateVersionFreezer} can
 * pin a template's controlled-term constraints at publish time.
 *
 * <b>Fail-safe by design.</b> Any non-200 response, timeout, or parse/network error yields empty, so
 * freeze-on-publish can never block or break a publish. So does an answer whose {@code id} is missing,
 * not a string, empty or blank. A published template cannot be changed, and readers refuse a pin with
 * an empty id, so stamping one would leave the template unreadable. When the terminology local store
 * is off (the production default), resolve-current returns 404 and nothing is pinned — the published
 * artifact is unchanged.
 */
public class TerminologyVersionResolver implements ControlledTermVersionFreezer.VersionResolver {

  private static final ObjectMapper MAPPER = JsonMapper.TOLERANT_MAPPER;

  private final String base;          // terminology base URL, trailing slash guaranteed
  private final @Nullable String authorization; // the publishing user's Authorization header (or null)
  private final RequestSender sender;
  private int skippedResolutionCount;
  private final Map<String, Set<String>> releaseIds = new HashMap<>();

  @FunctionalInterface
  interface RequestSender {
    HttpResponse<String> send(HttpRequest request) throws Exception;
  }

  public TerminologyVersionResolver(String terminologyBaseUrl, @Nullable String authorizationHeader) {
    this(terminologyBaseUrl, authorizationHeader, defaultSender());
  }

  TerminologyVersionResolver(String terminologyBaseUrl, @Nullable String authorizationHeader, RequestSender sender) {
    this.base = terminologyBaseUrl.endsWith("/") ? terminologyBaseUrl : terminologyBaseUrl + "/";
    this.authorization = authorizationHeader;
    this.sender = sender;
  }

  @Override
  public Optional<VersionSpec> currentVersionByAcronym(String acronym) {
    return get("versions/current?source_acronym=" + enc(acronym));
  }

  @Override
  public Optional<VersionSpec> currentVersionByAcronym(String sourceSystem, String acronym) {
    return get("versions/current?source_acronym=" + enc(acronym) + sourceSystemParam(sourceSystem));
  }

  @Override
  public Optional<VersionSpec> currentVersionByClassUri(URI classUri) {
    return get("versions/current?term_iri=" + enc(classUri.toString()));
  }

  @Override
  public Optional<VersionSpec> currentVersionByValueSetCollection(String vsCollection) {
    return get("versions/current?collection=" + enc(vsCollection));
  }

  @Override
  public Optional<VersionSpec> currentVersionByValueSetCollection(String sourceSystem, String vsCollection) {
    return get("versions/current?collection=" + enc(vsCollection) + sourceSystemParam(sourceSystem));
  }

  /**
   * Check a pre-existing pin by content identity, including historical releases. The resolver
   * lives for one publication. A missing catalogue or a malformed response proves nothing.
   */
  public boolean hasRelease(String acronym, String versionId) {
    return hasRelease("bioportal", acronym, versionId);
  }

  /** Source-explicit release check for {@code (sourceSystem, acronym, versionId)}. */
  public boolean hasRelease(String sourceSystem, String acronym, String versionId) {
    if (acronym == null || acronym.isBlank() || acronym.equals(".") || acronym.equals("..")
        || versionId == null || versionId.isBlank()) {
      return false;
    }
    String normalizedSystem = normalizeSystem(sourceSystem);
    String cacheKey = normalizedSystem + "\0" + acronym;
    return releaseIds.computeIfAbsent(cacheKey, ignored -> loadReleaseIds(normalizedSystem, acronym))
        .contains(versionId);
  }

  private Set<String> loadReleaseIds(String sourceSystem, String acronym) {
    if (releaseIds.size() >= 128) throw new IllegalStateException("Too many release catalogues");
    try {
      String segment = enc(acronym).replace("+", "%20");
      String query = isDefaultSystem(sourceSystem) ? "" : "?source_system=" + enc(sourceSystem);
      HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + "bioportal/ontologies/" + segment
          + "/versions" + query)).timeout(Duration.ofSeconds(3)).GET();
      if (authorization != null) request.header("Authorization", authorization);
      HttpResponse<String> response = sender.send(request.build());
      if (response.statusCode() != 200) throw new IllegalStateException("Release catalogue unavailable");
      JsonNode versions = MAPPER.readTree(response.body());
      if (versions == null || !versions.isArray() || versions.isEmpty())
        throw new IllegalStateException("Missing release catalogue");
      Set<String> ids = new HashSet<>();
      for (JsonNode version : versions) {
        JsonNode id = version.path("versionId");
        if (!id.isTextual() || id.asText().isBlank()) throw new IllegalStateException("Invalid release identity");
        ids.add(id.asText());
      }
      return Set.copyOf(ids);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Release lookup interrupted", e);
    } catch (Exception e) {
      throw new IllegalStateException("Cannot verify terminology releases", e);
    }
  }

  /** Number of requested pins that could not be resolved during this publish operation. */
  public int getSkippedResolutionCount() {
    return skippedResolutionCount;
  }

  private Optional<VersionSpec> get(String path) {
    try {
      HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path))
          .timeout(Duration.ofSeconds(3)).GET();
      if (authorization != null) {
        request.header("Authorization", authorization);
      }
      HttpResponse<String> response = sender.send(request.build());
      if (response.statusCode() != 200) {
        skippedResolutionCount++;
        return Optional.empty();
      }
      JsonNode triple = MAPPER.readTree(response.body());
      JsonNode id = triple.get("id");
      if (id == null || !id.isTextual() || id.asText().isBlank()) {
        skippedResolutionCount++;
        return Optional.empty();
      }
      return Optional.of(new VersionSpec(id.asText(),
          text(triple, "effectiveDate"), text(triple, "declaredVersion")));
    } catch (Exception failSafe) {
      skippedResolutionCount++;
      return Optional.empty(); // never block or break publish
    }
  }

  private static Optional<String> text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value != null && value.isTextual() ? Optional.of(value.asText()) : Optional.empty();
  }

  private static String sourceSystemParam(@Nullable String sourceSystem) {
    String normalized = normalizeSystem(sourceSystem);
    return isDefaultSystem(normalized) ? "" : "&source_system=" + enc(normalized);
  }

  private static String normalizeSystem(@Nullable String sourceSystem) {
    if (sourceSystem == null || sourceSystem.isBlank()) {
      return "bioportal";
    }
    return sourceSystem.trim().toLowerCase(java.util.Locale.ROOT);
  }

  private static boolean isDefaultSystem(String normalized) {
    return "bioportal".equals(normalized);
  }

  private static String enc(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static RequestSender defaultSender() {
    HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    return request -> http.send(request, HttpResponse.BodyHandlers.ofString());
  }
}
