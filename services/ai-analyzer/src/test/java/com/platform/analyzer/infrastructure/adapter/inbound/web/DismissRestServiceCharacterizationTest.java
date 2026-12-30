package com.platform.analyzer.infrastructure.adapter.inbound.web;

import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerDismissalMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerMessagingHandoffMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.model.entity.AnalysisLifecycle;
import com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.port.outbound.AnalysisLifecycleRepositoryPort;
import com.platform.analyzer.domain.port.outbound.LifecycleMessagingPort;
import com.platform.analyzer.domain.service.DismissAnalysisService;
import com.platform.analyzer.infrastructure.adapter.inbound.web.controller.AnalysisDismissalController;
import com.platform.analyzer.infrastructure.adapter.inbound.web.exception.GlobalExceptionHandler;
import org.apache.kafka.common.KafkaException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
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
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * pipeline-observability 20.2.5, step 1: characterization of {@code POST /api/v1/analyses/{id}/dismiss} with the
 * REAL {@link DismissAnalysisService} (not a mocked use case) for the two failure paths that
 * {@code RestFailureCharacterizationTest} only covers with a mocked use case: a persistence failure and a synchronous
 * publication failure after a successful save (KL-3). It RECORDS current behavior; it does not assert that the
 * behavior is desirable. Real embedded servlet container, real {@link AnalysisDismissalController} and
 * {@link GlobalExceptionHandler}; only the external ports are mocked. The same assertions must hold after the
 * instrumentation; only the service construction in {@link WebSlice} may change.
 */
@SpringBootTest(
        classes = DismissRestServiceCharacterizationTest.WebSlice.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("REST dismiss with the real service: characterization of persistence and publication failures (20.2.5)")
class DismissRestServiceCharacterizationTest {

    private static final String ID = "payment-7d9f8b-xkp2q-1785406530123";

    @Configuration
    @ImportAutoConfiguration({
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            ErrorMvcAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            JacksonAutoConfiguration.class})
    @Import({AnalysisDismissalController.class, GlobalExceptionHandler.class})
    static class WebSlice {
        @Bean
        DismissAnalysisService dismissAnalysisService(AnalysisLifecycleRepositoryPort repository,
                                                      LifecycleMessagingPort messagingPort) {
            return new DismissAnalysisService(repository, messagingPort, new MicrometerDismissalMetrics(new SimpleMeterRegistry()), new MicrometerMessagingHandoffMetrics(new SimpleMeterRegistry()));
        }
    }

    @LocalServerPort
    private int port;

    @MockitoBean
    private AnalysisLifecycleRepositoryPort repository;

    @MockitoBean
    private LifecycleMessagingPort messagingPort;

    @Autowired
    private ObjectMapper mapper;

    private record Observed(int status, String contentType, Optional<String> correlationHeader, JsonNode body,
                            String raw) {
    }

    @BeforeEach
    void setUp() {
        reset(repository, messagingPort);
        when(repository.findById(ID)).thenReturn(Optional.of(new AnalysisLifecycle(ID,
                new AiAnalysis("payment-7d9f8b-xkp2q", "prod", "CRITICAL_FAILURE", "OOMKilled", List.of("x")))));
    }

    private Observed dismiss(String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/v1/analyses/" + ID + "/dismiss"));
        builder = body == null
                ? builder.POST(HttpRequest.BodyPublishers.noBody())
                : builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> response = HttpClient.newHttpClient().send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        return new Observed(response.statusCode(), response.headers().firstValue("Content-Type").orElse(""),
                response.headers().firstValue("X-Correlation-Id"), mapper.readTree(response.body()), response.body());
    }

    private static void assertFrameworkDefault500(Observed observed, String secret) {
        assertThat(observed.status()).isEqualTo(500);
        assertThat(observed.contentType()).startsWith("application/json");
        assertThat(observed.correlationHeader()).isEmpty();
        assertThat(observed.body().get("status").asInt()).isEqualTo(500);
        assertThat(observed.body().get("error").asText()).isEqualTo("Internal Server Error");
        assertThat(observed.body().get("path").asText()).isEqualTo("/api/v1/analyses/" + ID + "/dismiss");
        // Not an RFC 7807 problem produced by GlobalExceptionHandler; the exception message is not leaked.
        assertThat(observed.body().has("type")).isFalse();
        assertThat(observed.body().has("title")).isFalse();
        assertThat(observed.raw()).doesNotContain(secret);
    }

    @Test
    @DisplayName("control: success -> 200 {id, status DISMISSED}; saved and published once")
    void success() throws Exception {
        Observed observed = dismiss("{\"reason\":\"noise\"}");

        assertThat(observed.status()).isEqualTo(200);
        assertThat(observed.contentType()).isEqualTo("application/json");
        assertThat(observed.correlationHeader()).isEmpty();
        assertThat(observed.body().get("id").asText()).isEqualTo(ID);
        assertThat(observed.body().get("status").asText()).isEqualTo("DISMISSED");
        verify(repository, times(1)).save(any());
        ArgumentCaptor<AnalysisLifecycleEvent> event = ArgumentCaptor.forClass(AnalysisLifecycleEvent.class);
        verify(messagingPort, times(1)).publishLifecycleEvent(event.capture());
        assertThat(event.getValue().newStatus()).isEqualTo("DISMISSED");
        assertThat(event.getValue().resolutionReason()).isEqualTo("noise");
    }

    @Test
    @DisplayName("persistence failure (save throws PermanentPersistenceException) -> framework default 500, nothing published")
    void persistenceFailure() throws Exception {
        doThrow(new PermanentPersistenceException("secret-persistence-detail")).when(repository).save(any());

        assertFrameworkDefault500(dismiss(null), "secret-persistence-detail");

        verify(messagingPort, never()).publishLifecycleEvent(any());
    }

    @Test
    @DisplayName("synchronous publication failure after a successful save -> framework default 500 (KL-3), saved once")
    void publicationFailureAfterSave() throws Exception {
        doThrow(new KafkaException("secret-publish-detail")).when(messagingPort).publishLifecycleEvent(any());

        assertFrameworkDefault500(dismiss(null), "secret-publish-detail");

        verify(repository, times(1)).save(any());
        verify(messagingPort, times(1)).publishLifecycleEvent(any());
    }
}
