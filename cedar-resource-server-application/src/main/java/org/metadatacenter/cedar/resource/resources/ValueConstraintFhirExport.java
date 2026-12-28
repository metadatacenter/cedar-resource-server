package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintReference;
import org.metadatacenter.artifacts.model.valueconstraint.fhir.FhirCodeSystemResolver;
import org.metadatacenter.artifacts.model.valueconstraint.fhir.FhirExchangeDiagnostic;
import org.metadatacenter.artifacts.model.valueconstraint.fhir.FhirExchangeReport;
import org.metadatacenter.artifacts.model.valueconstraint.fhir.FhirValueSetExporter;
import org.metadatacenter.artifacts.model.valueconstraint.fhir.FhirVersion;
import org.metadatacenter.artifacts.model.valueconstraint.fhir.HttpFhirCodeSystemResolver;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.id.CedarValueConstraintId;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.url.MicroserviceUrlUtil;
import org.metadatacenter.util.http.CedarResponse;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Exports a stored CEDAR value constraint as a FHIR R4 or R5 ValueSet JSON attachment for
 * {@code GET /value-constraints/{id}/download?format=fhir-r4|fhir-r5} and
 * {@code GET /open/value-constraints/{id}/download?format=fhir-r4|fhir-r5}.
 */
final class ValueConstraintFhirExport {

  static final String FORMAT_FHIR_R4 = "fhir-r4";
  static final String FORMAT_FHIR_R5 = "fhir-r5";
  static final String QP_PIN_EXTENSIONS = "pin_extensions";
  static final String MEDIA_TYPE_FHIR_JSON = "application/fhir+json";
  static final String HEADER_FIDELITY = "X-Cedar-Fhir-Fidelity";
  static final String HEADER_PIN_PRECISION_LOSS = "X-Cedar-Fhir-Pin-Precision-Loss";
  static final String HEADER_DIAGNOSTICS_COUNT = "X-Cedar-Fhir-Diagnostics-Count";

  private static final HttpClient TERMINOLOGY = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(5))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build();

  private ValueConstraintFhirExport() {
  }

  /**
   * Returns the requested FHIR release if {@code format} is {@code fhir-r4} or {@code fhir-r5},
   * or empty if {@code format} asks for another representation.
   */
  static Optional<FhirVersion> requestedFhirFormat(MultivaluedMap<String, String> queryParams) {
    List<String> values = queryParams.get("format");
    if (values == null || values.size() != 1) {
      return Optional.empty();
    }
    String raw = values.get(0);
    if (raw == null) {
      return Optional.empty();
    }
    String norm = raw.trim().toLowerCase(Locale.ROOT);
    if (FORMAT_FHIR_R4.equals(norm)) return Optional.of(FhirVersion.R4);
    if (FORMAT_FHIR_R5.equals(norm)) return Optional.of(FhirVersion.R5);
    return Optional.empty();
  }

  /**
   * Parses {@code pin_extensions} (default {@code true}); returns {@code null} when malformed or repeated.
   */
  static @Nullable Boolean parsePinExtensions(MultivaluedMap<String, String> queryParams) {
    List<String> values = queryParams.get(QP_PIN_EXTENSIONS);
    if (values == null || values.isEmpty()) {
      return Boolean.TRUE;
    }
    if (values.size() != 1 || values.get(0) == null) {
      return null;
    }
    String norm = values.get(0).trim().toLowerCase(Locale.ROOT);
    if ("true".equals(norm)) return Boolean.TRUE;
    if ("false".equals(norm)) return Boolean.FALSE;
    return null;
  }

  static Response exportStored(
      CedarConfig config,
      @Nullable CedarRequestContext context,
      @Nullable MicroserviceUrlUtil urls,
      ObjectNode storedJson,
      String fileStem,
      FhirVersion fhirVersion,
      boolean includePinExtensions) {
    FhirCodeSystemResolver resolver = new HttpFhirCodeSystemResolver(
        config.getServers().getTerminology().getBase(), TERMINOLOGY, Duration.ofSeconds(30));
    FhirCodeSystemResolver.ValueSetReferenceResolver refResolver =
        (context != null && urls != null) ? liveReferenceResolver(config, context, urls)
            : FhirCodeSystemResolver.ValueSetReferenceResolver.NONE;
    return exportWithResolver(resolver, refResolver, storedJson, fileStem, fhirVersion, includePinExtensions);
  }

  static Response exportWithResolver(
      FhirCodeSystemResolver resolver,
      FhirCodeSystemResolver.ValueSetReferenceResolver refResolver,
      ObjectNode storedJson,
      String fileStem,
      FhirVersion fhirVersion,
      boolean includePinExtensions) {
    ValueConstraintArtifact artifact;
    try {
      artifact = new JsonValueConstraintReader().readValueConstraintArtifact(storedJson);
    } catch (RuntimeException e) {
      return CedarResponse.status(CedarResponseStatus.NOT_ACCEPTABLE)
          .errorKey(CedarErrorKey.INVALID_DATA)
          .message("The stored value constraint could not be read for FHIR export: " + e.getMessage())
          .build();
    }

    FhirValueSetExporter exporter = new FhirValueSetExporter(resolver, refResolver);
    FhirValueSetExporter.ExportResult result;
    try {
      result = exporter.export(artifact,
          new FhirValueSetExporter.ExportOptions(fhirVersion, includePinExtensions, includePinExtensions));
    } catch (IllegalStateException e) {
      return ValueConstraintEvaluation.terminologyUnavailable();
    }

    FhirExchangeReport report = result.report();
    if (!report.isSupported() || result.valueSet().isEmpty()) {
      String detail = report.diagnostics().stream()
          .filter(d -> d.severity() == FhirExchangeDiagnostic.Severity.ERROR)
          .map(d -> d.code() + " (" + d.path() + "): " + d.message())
          .findFirst()
          .orElse("This value constraint cannot be exported as a FHIR " + fhirVersion.release() + " ValueSet.");
      return CedarResponse.notAcceptable()
          .errorKey(CedarErrorKey.INVALID_INPUT)
          .message(detail)
          .parameter("fhirVersion", fhirVersion.release())
          .parameter("fidelity", report.fidelity().wireValue())
          .build();
    }

    byte[] payload;
    try {
      payload = JsonMapper.PRETTY_MAPPER.writeValueAsBytes(result.valueSet().get());
    } catch (IOException e) {
      return CedarResponse.internalServerError()
          .errorKey(CedarErrorKey.UPSTREAM_SERVER_ERROR)
          .message("Failed to serialize FHIR ValueSet JSON.")
          .build();
    }

    String fhirMinor = fhirVersion == FhirVersion.R5 ? "5.0" : "4.0";
    String filename = fileStem + "-" + fhirVersion.formatToken() + ".json";
    return Response.ok(payload, MEDIA_TYPE_FHIR_JSON + "; fhirVersion=" + fhirMinor)
        .header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
        .header("Cache-Control", ValueConstraintEvaluation.NO_STORE)
        .header("Content-Disposition", "attachment; filename=\"" + filename + "\"")
        .header(HEADER_FIDELITY, report.fidelity().wireValue())
        .header(HEADER_PIN_PRECISION_LOSS, Boolean.toString(report.hasPinPrecisionLoss()))
        .header(HEADER_DIAGNOSTICS_COUNT, Integer.toString(report.diagnostics().size()))
        .build();
  }

  private static FhirCodeSystemResolver.ValueSetReferenceResolver liveReferenceResolver(
      CedarConfig config, CedarRequestContext context, MicroserviceUrlUtil urls) {
    return new FhirCodeSystemResolver.ValueSetReferenceResolver() {
      @Override
      public Optional<ValueConstraintReference> resolveFhirValueSet(String canonicalUrl, @Nullable String version) {
        return Optional.empty();
      }

      @Override
      public Optional<String> resolveCedarReference(ValueConstraintReference reference) {
        try {
          String url = ValueConstraintEvaluation.exactVersionUrl(
              urls, CedarValueConstraintId.build(reference.id().toString()), reference.version().toString());
          ValueConstraintCommandSource.Answer ans = ValueConstraintEvaluation.read(config, context, url);
          if (ans.status() == 200 && ans.body() != null) {
            JsonNode node = JsonMapper.STRICT_MAPPER.readTree(ans.body());
            JsonNode ident = node.get("schema:identifier");
            if (ident != null && ident.isTextual() && !ident.textValue().isBlank()) {
              return Optional.of(ident.textValue().trim());
            }
          }
        } catch (IOException | CedarException | RuntimeException ignored) {
          // Fall back to CEDAR reference @id
        }
        return Optional.empty();
      }
    };
  }
}
