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
import java.util.Map;
import java.util.Optional;

/**
 * A {@link ControlledTermVersionFreezer.VersionResolver} that calls the terminology server's
 * resolve-current endpoints so {@link org.metadatacenter.artifacts.util.TemplateVersionFreezer} can
 * pin a template's controlled-term constraints at publish time.
 *
 * Failed lookups are counted so the publication command can refuse an incomplete freeze.
 * Unversioned service requires an explicit matching response. Existing pins are checked independently.
 */
public class TerminologyVersionResolver implements ControlledTermVersionFreezer.VersionResolver {

  private static final ObjectMapper MAPPER = JsonMapper.TOLERANT_MAPPER;

  private final String base;          // terminology base URL, trailing slash guaranteed
  private final @Nullable String authorization; // the publishing user's Authorization header (or null)
  private final RequestSender sender;
  private int skippedResolutionCount;
  private final Map<String, Boolean> confirmed = new HashMap<>();

  @Override
  public boolean servesUnversioned(String system, String acronym) {
    if (!ControlledTermVersionFreezer.reviewedSource(system, acronym)) return false;
    return confirmed.computeIfAbsent(system + ":" + acronym, ignored -> {
      try {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + "versions/current?source_acronym="
            + enc(acronym) + sourceSystemParam(system))).timeout(Duration.ofSeconds(3)).GET();
        if (authorization != null) request.header("Authorization", authorization);
        HttpResponse<String> result = sender.send(request.build());
        if (result.statusCode() == 200) {
          JsonNode body = MAPPER.readTree(result.body());
          if (body != null && body.isObject() && !body.has("id")
              && "unversioned".equals(body.path("mode").textValue())
              && ControlledTermVersionFreezer.CURRENT_SOURCE.equals(body.path("sourceSystem").textValue())
              && acronym.equals(body.path("sourceAcronym").textValue())) return true;
          if (body != null && body.path("id").isTextual() && !body.path("id").asText().isBlank()
              && isDefaultSystem(normalizeSystem(system))) return false;
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } catch (Exception failure) {
        throw new IllegalStateException("Cannot check distribution for " + acronym, failure);
      }
      skippedResolutionCount++;
      throw new IllegalStateException("No confirmed distribution for " + acronym);
    });
  }

  @Override
  public void verifyExistingPin(String system, String acronym, String id) {
    if (ControlledTermVersionFreezer.CURRENT_SOURCE.equals(normalizeSystem(system))
        || !hasRelease(system, acronym, id))
      throw new IllegalStateException("Cannot verify pinned release for " + acronym);
  }

  private record Pin(String system, String acronym, String id) {}
  private final Map<Pin, Boolean> verifiedPins = new HashMap<>();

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

  /**
   * Both selectors go in one request, so the server checks the term in the release whose ID it returns. A
   * server that does not support the pair refuses it with 400, which leaves the class unresolved.
   */
  @Override
  public Optional<VersionSpec> currentVersionByClass(String sourceSystem, String acronym, URI classUri) {
    return get("versions/current?source_acronym=" + enc(acronym) + "&term_iri=" + enc(classUri.toString())
        + sourceSystemParam(sourceSystem));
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
        || versionId == null || versionId.isBlank() || !versionId.equals(versionId.strip())
        || "latest".equalsIgnoreCase(versionId)) {
      return false;
    }
    Pin pin = new Pin(normalizeSystem(sourceSystem), acronym, versionId);
    return verifiedPins.computeIfAbsent(pin, this::checkPin);
  }

  private boolean checkPin(Pin pin) {
    if (verifiedPins.size() >= 128) throw new IllegalStateException("Too many release lookups");
    try {
      // The picker lists one extraction per publisher release. Older saved IDs require
      // an exact check against the same source, even after a newer extraction is installed.
      String segment = enc(pin.acronym()).replace("+", "%20");
      String query = "?version_id=" + enc(pin.id()) + sourceSystemParam(pin.system());
      HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + "bioportal/ontologies/" + segment
          + "/versions" + query)).timeout(Duration.ofSeconds(3)).GET();
      if (authorization != null) request.header("Authorization", authorization);
      HttpResponse<String> response = sender.send(request.build());
      if (response.statusCode() != 200) throw new IllegalStateException("Release catalogue unavailable");
      JsonNode versions = MAPPER.readTree(response.body());
      if (versions == null || !versions.isArray() || versions.isEmpty())
        throw new IllegalStateException("Missing release catalogue");
      boolean matched = false;
      for (JsonNode version : versions) {
        JsonNode id = version.path("versionId");
        if (!id.isTextual() || id.asText().isBlank()) throw new IllegalStateException("Invalid release identity");
        if (pin.id().equals(id.asText())) matched = true;
      }
      return matched;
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
      if (id == null || !id.isTextual() || id.asText().isBlank() || "latest".equalsIgnoreCase(id.asText())
          || !id.asText().equals(id.asText().strip()) || "unversioned".equals(triple.path("mode").textValue())) {
        skippedResolutionCount++;
        return Optional.empty();
      }
      return Optional.of(new VersionSpec(id.asText(),
          text(triple, "effectiveDate"), text(triple, "declaredVersion")));
    } catch (Exception failSafe) {
      skippedResolutionCount++;
      return Optional.empty();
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
