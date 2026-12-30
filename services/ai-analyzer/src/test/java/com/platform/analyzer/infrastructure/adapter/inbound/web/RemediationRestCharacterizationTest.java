package com.platform.analyzer.infrastructure.adapter.inbound.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.exception.RemediationException;
import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.valueobject.RemediationResult;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import com.platform.analyzer.domain.port.outbound.RemediationPort;
import com.platform.analyzer.domain.service.RemediationOrchestrator;
import com.platform.analyzer.infrastructure.adapter.inbound.web.controller.RemediationController;
import com.platform.analyzer.infrastructure.adapter.inbound.web.exception.GlobalExceptionHandler;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationVerdictMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * pipeline-observability 20.2.4, step 1: characterization of {@code POST /api/v1/remediations}. It RECORDS the
 * current HTTP responses (status, content type, body, {@code X-Correlation-Id}); it does not assert that they are
 * desirable. It runs a real embedded servlet container with the real {@link RemediationController}, the real
 * {@link GlobalExceptionHandler} and the real {@link RemediationOrchestrator}; only the external ports
 * ({@link RemediationPort}, {@link AiAnalysisRepositoryPort}) are mocked. The same assertions must hold after the
 * instrumentation of the orchestrator; only its construction in {@link WebSlice} may change.
 */
@SpringBootTest(
        classes = RemediationRestCharacterizationTest.WebSlice.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("REST remediation: characterization of the current HTTP responses (20.2.4)")
class RemediationRestCharacterizationTest {

    private static final String CORRELATION_ID = "11111111-2222-3333-4444-555555555555";
    private static final Instant APPLIED = Instant.parse("2026-01-01T00:00:00Z");

    @Configuration
    @ImportAutoConfiguration({
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            ErrorMvcAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            ValidationAutoConfiguration.class})
    @Import({RemediationController.class, GlobalExceptionHandler.class})
    static class WebSlice {
        @Bean
        RemediationOrchestrator remediationOrchestrator(RemediationPort remediationPort,
                                                        AiAnalysisRepositoryPort analysisRepository) {
            return new RemediationOrchestrator(remediationPort, analysisRepository,
                    Clock.fixed(Instant.parse("2026-07-30T10:15:30Z"), ZoneOffset.UTC),
                    new MicrometerRemediationVerdictMetrics(new SimpleMeterRegistry()),
                    new MicrometerRemediationMetrics(new SimpleMeterRegistry()));
        }
    }

    @LocalServerPort
    private int port;

    @MockitoBean
    private RemediationPort remediationPort;

    @MockitoBean
    private AiAnalysisRepositoryPort analysisRepository;

    @Autowired
    private ObjectMapper mapper;

    private record Observed(int status, String contentType, Optional<String> correlationHeader, JsonNode body) {
    }

    @BeforeEach
    void setUp() {
        reset(remediationPort, analysisRepository);
        when(analysisRepository.saveIfAbsent(any())).thenReturn(PersistenceOutcome.CREATED);
    }

    private Observed post(String json) throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/remediations"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
        return new Observed(response.statusCode(),
                response.headers().firstValue("Content-Type").orElse(""),
                response.headers().firstValue("X-Correlation-Id"),
                mapper.readTree(response.body()));
    }

    private static String request(String action, String extraFields) {
        return """
                {"correlationId":"%s","action":"%s","deploymentName":"payment","namespace":"prod"%s}"""
                .formatted(CORRELATION_ID, action, extraFields);
    }

    private static String restart() {
        return request("restart_deployment", "");
    }

    private static RemediationResult.Failure portFailure(String action, String code, String message) {
        return new RemediationResult.Failure(action, code, message, APPLIED);
    }

    private void assertProblem(Observed observed, int status, String title, String type, String action,
                               String errorCode, String detail) {
        assertThat(observed.status()).isEqualTo(status);
        assertThat(observed.contentType()).isEqualTo("application/problem+json");
        assertThat(observed.correlationHeader()).contains(CORRELATION_ID);
        JsonNode body = observed.body();
        assertThat(body.get("status").asInt()).isEqualTo(status);
        assertThat(body.get("title").asText()).isEqualTo(title);
        assertThat(body.get("type").asText()).isEqualTo(type);
        assertThat(body.get("detail").asText()).isEqualTo(detail);
        assertThat(body.get("correlationId").asText()).isEqualTo(CORRELATION_ID);
        assertThat(body.get("action").asText()).isEqualTo(action);
        assertThat(body.get("errorCode").asText()).isEqualTo(errorCode);
    }

    @Test
    @DisplayName("success -> 200 with RemediationResponse and X-Correlation-Id; HEALTHY verdict persisted")
    void success() throws Exception {
        when(remediationPort.restartDeployment(any())).thenReturn(
                new RemediationResult.Success("restart_deployment", APPLIED, Map.of("restartedAt", "now")));

        Observed observed = post(restart());

        assertThat(observed.status()).isEqualTo(200);
        assertThat(observed.contentType()).isEqualTo("application/json");
        assertThat(observed.correlationHeader()).contains(CORRELATION_ID);
        assertThat(observed.body().get("correlationId").asText()).isEqualTo(CORRELATION_ID);
        assertThat(observed.body().get("action").asText()).isEqualTo("restart_deployment");
        assertThat(observed.body().get("status").asText()).isEqualTo("completed");
        assertThat(observed.body().get("timestamp").asText()).isEqualTo("2026-01-01T00:00:00Z");
        assertThat(observed.body().get("details").get("restartedAt").asText()).isEqualTo("now");
        verify(analysisRepository, times(1)).saveIfAbsent(any());
    }

    @Test
    @DisplayName("success with a failing HEALTHY-verdict persistence -> still 200 (route L never changes the result)")
    void successWithPersistenceFailure() throws Exception {
        when(remediationPort.restartDeployment(any())).thenReturn(
                new RemediationResult.Success("restart_deployment", APPLIED, Map.of()));
        when(analysisRepository.saveIfAbsent(any())).thenThrow(new IllegalStateException("store down"));

        Observed observed = post(restart());

        assertThat(observed.status()).isEqualTo(200);
        assertThat(observed.body().get("status").asText()).isEqualTo("completed");
    }

    @Test
    @DisplayName("scale_deployment without replicas -> local INVALID_PARAMS -> 400, port not called")
    void scaleWithoutReplicas() throws Exception {
        Observed observed = post(request("scale_deployment", ""));

        assertProblem(observed, 400, "Invalid Remediation Parameters", "urn:problem-type:remediation-failure",
                "scale_deployment", "INVALID_PARAMS", "replicas is required for scale_deployment");
        verifyNoInteractions(remediationPort);
        verify(analysisRepository, never()).saveIfAbsent(any());
    }

    @Test
    @DisplayName("fix_container_image without containerName -> local INVALID_PARAMS -> 400, port not called")
    void fixWithoutContainerName() throws Exception {
        Observed observed = post(request("fix_container_image", ",\"correctImage\":\"nginx:1.27\""));

        assertProblem(observed, 400, "Invalid Remediation Parameters", "urn:problem-type:remediation-failure",
                "fix_container_image", "INVALID_PARAMS", "containerName is required for fix_container_image");
        verifyNoInteractions(remediationPort);
    }

    @Test
    @DisplayName("fix_container_image without correctImage -> local INVALID_PARAMS -> 400, port not called")
    void fixWithoutCorrectImage() throws Exception {
        Observed observed = post(request("fix_container_image", ",\"containerName\":\"app\""));

        assertProblem(observed, 400, "Invalid Remediation Parameters", "urn:problem-type:remediation-failure",
                "fix_container_image", "INVALID_PARAMS", "correctImage is required for fix_container_image");
        verifyNoInteractions(remediationPort);
    }

    @Test
    @DisplayName("action outside @Pattern -> DTO validation 400 (Validation Error), no X-Correlation-Id, orchestrator not reached")
    void dtoValidation() throws Exception {
        Observed observed = post(request("delete_namespace", ""));

        assertThat(observed.status()).isEqualTo(400);
        assertThat(observed.contentType()).isEqualTo("application/problem+json");
        assertThat(observed.correlationHeader()).isEmpty();
        assertThat(observed.body().get("title").asText()).isEqualTo("Validation Error");
        assertThat(observed.body().get("type").asText()).isEqualTo("urn:problem-type:validation-error");
        assertThat(observed.body().get("errors").has("action")).isTrue();
        verifyNoInteractions(remediationPort, analysisRepository);
    }

    @ParameterizedTest(name = "port {0} -> {1} {2}")
    @CsvSource({
            "CIRCUIT_OPEN, 503, Mutation Circuit Breaker Open, urn:problem-type:mutation-circuit-breaker-open",
            "RESOURCE_NOT_FOUND, 404, Resource Not Found, urn:problem-type:remediation-failure",
            "FORBIDDEN, 403, Namespace Not Authorized, urn:problem-type:remediation-failure",
            "INVALID_PARAMS, 400, Invalid Remediation Parameters, urn:problem-type:remediation-failure",
            "TIMEOUT, 502, Remediation Upstream Failure, urn:problem-type:remediation-failure",
            "UPSTREAM_FAILURE, 502, Remediation Upstream Failure, urn:problem-type:remediation-failure",
            "MCP_ERROR_-32700, 502, Remediation Upstream Failure, urn:problem-type:remediation-failure"})
    @DisplayName("Failure returned by the port is mapped by errorCode")
    void portFailures(String code, int status, String title, String type) throws Exception {
        when(remediationPort.restartDeployment(any())).thenReturn(
                portFailure("restart_deployment", code, "detail of " + code));

        Observed observed = post(restart());

        assertProblem(observed, status, title, type, "restart_deployment", code, "detail of " + code);
        verify(analysisRepository, never()).saveIfAbsent(any());
    }

    @Test
    @DisplayName("RemediationException from the port -> GlobalExceptionHandler 502, no X-Correlation-Id")
    void remediationException() throws Exception {
        when(remediationPort.restartDeployment(any())).thenThrow(new RemediationException("mcp unreachable"));

        Observed observed = post(restart());

        assertThat(observed.status()).isEqualTo(502);
        assertThat(observed.contentType()).isEqualTo("application/problem+json");
        assertThat(observed.correlationHeader()).isEmpty();
        assertThat(observed.body().get("title").asText()).isEqualTo("Remediation Upstream Failure");
        assertThat(observed.body().get("type").asText()).isEqualTo("urn:problem-type:remediation-upstream-failure");
        assertThat(observed.body().get("detail").asText())
                .isEqualTo("Remediation upstream failure: the MCP Server could not execute the mutation.");
        assertThat(observed.body().has("errorCode")).isFalse();
        verify(analysisRepository, never()).saveIfAbsent(any());
        clearInvocations(remediationPort);
    }
}
