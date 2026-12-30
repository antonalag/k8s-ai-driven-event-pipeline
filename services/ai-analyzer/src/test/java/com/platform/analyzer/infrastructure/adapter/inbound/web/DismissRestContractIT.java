package com.platform.analyzer.infrastructure.adapter.inbound.web;

import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerDismissalMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerMessagingHandoffMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.domain.port.inbound.DismissAnalysisUseCase;
import com.platform.analyzer.domain.port.outbound.LifecycleMessagingPort;
import com.platform.analyzer.domain.service.DismissAnalysisService;
import com.platform.analyzer.infrastructure.adapter.inbound.web.controller.AnalysisDismissalController;
import com.platform.analyzer.infrastructure.adapter.inbound.web.exception.GlobalExceptionHandler;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.AiAnalysisDocument;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchAnalysisRepository;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchLifecycleRepositoryAdapter;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.SpringDataAiAnalysisRepository;
import com.platform.analyzer.infrastructure.config.bean.OpenSearchRepositoryConfig;
import com.platform.analyzer.infrastructure.integration.OpenSearchTestContainer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.opensearch.spring.boot.autoconfigure.OpenSearchRestClientAutoConfiguration;
import org.opensearch.spring.boot.autoconfigure.OpenSearchRestHighLevelClientAutoConfiguration;
import org.opensearch.spring.boot.autoconfigure.data.OpenSearchDataAutoConfiguration;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Tasks 5.3 and 10.5 (scenarios S13, S19): the HTTP contract of {@code POST /api/v1/analyses/{id}/dismiss} through the
 * whole real stack: real embedded server, the real controller and {@code GlobalExceptionHandler}, the real
 * {@code DismissAnalysisService}, the real lifecycle adapter and a REAL OpenSearch. The races happen in the server: a
 * hook on the repository's read lets a competitor change or delete the document at a precise point (after the service's
 * read, or after the adapter's own read so that its write is rejected by OpenSearch with a real version conflict).
 * Beyond the status code, every RFC 7807 field the handlers define is asserted: {@code type}, {@code title},
 * {@code status}, {@code detail} and the extension members {@code analysisId} / {@code currentStatus}, plus the media type.
 */
@Tag("integration")
@Testcontainers
@SpringBootTest(classes = DismissRestContractIT.Config.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Dismiss endpoint: HTTP and RFC 7807 contract on the real stack (tasks 5.3, 10.5)")
class DismissRestContractIT {

    @Container
    static final GenericContainer<?> OPENSEARCH = OpenSearchTestContainer.create();

    @DynamicPropertySource
    static void openSearch(DynamicPropertyRegistry registry) {
        registry.add("opensearch.uris", () -> OpenSearchTestContainer.uri(OPENSEARCH));
    }

    /** Called with the ordinal of each read the lifecycle adapter makes (1 = the service's findById, 2 = save's read, ...). */
    static final class ReadHook {
        final AtomicInteger reads = new AtomicInteger();
        final AtomicReference<IntConsumer> after = new AtomicReference<>();

        void reset() {
            reads.set(0);
            after.set(null);
        }
    }

    @Configuration
    @ImportAutoConfiguration({
            ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
            JacksonAutoConfiguration.class, OpenSearchRestClientAutoConfiguration.class,
            OpenSearchRestHighLevelClientAutoConfiguration.class, OpenSearchDataAutoConfiguration.class})
    @Import({AnalysisDismissalController.class, GlobalExceptionHandler.class, OpenSearchRepositoryConfig.class,
            OpenSearchAnalysisRepository.class})
    static class Config {
        @Bean
        ReadHook readHook() {
            return new ReadHook();
        }

        @Bean
        List<AnalysisLifecycleEvent> publishedEvents() {
            return new CopyOnWriteArrayList<>();
        }

        @Bean
        DismissAnalysisUseCase dismissAnalysisUseCase(SpringDataAiAnalysisRepository real, ReadHook hook,
                                                      List<AnalysisLifecycleEvent> published) {
            SpringDataAiAnalysisRepository hooked = mock(SpringDataAiAnalysisRepository.class, AdditionalAnswers.delegatesTo(real));
            doAnswer(invocation -> {
                Object result = real.findById(invocation.getArgument(0));   // the real read first
                int ordinal = hook.reads.incrementAndGet();
                IntConsumer after = hook.after.get();
                if (after != null) {
                    after.accept(ordinal);                                     // then the competitor acts
                }
                return result;
            }).when(hooked).findById(anyString());
            LifecycleMessagingPort messaging = published::add;
            return new DismissAnalysisService(new OpenSearchLifecycleRepositoryAdapter(hooked), messaging, new MicrometerDismissalMetrics(new SimpleMeterRegistry()), new MicrometerMessagingHandoffMetrics(new SimpleMeterRegistry()));
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private SpringDataAiAnalysisRepository repository;
    @Autowired
    private OpenSearchAnalysisRepository creator;
    @Autowired
    private ReadHook hook;
    @Autowired
    private List<AnalysisLifecycleEvent> published;

    private static final String POD = "chaos-crashloop-pod";
    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final String ID = POD + "-1785406530123";

    @BeforeEach
    void clean() {
        repository.deleteAll();
        hook.reset();
        published.clear();
    }

    private void createPending() {
        creator.saveIfAbsent(PersistableAnalysis.fromEvent(new AiAnalysisEvent(POD, "chaos-validation", "CRITICAL_FAILURE",
                "root cause", List.of("kubectl get pods"), List.of("describe_pod"), true, "llama3.1", ANALYZED_AT, null)));
    }

    private OpenSearchLifecycleRepositoryAdapter competitor() {
        return new OpenSearchLifecycleRepositoryAdapter(repository);
    }

    private record Http(int status, String contentType, JsonNode body) { }

    private Http dismiss(String id, String reason) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/analyses/" + id + "/dismiss"))
                .header("Content-Type", "application/json");
        request.POST(reason == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString("{\"reason\":\"" + reason + "\"}"));
        HttpResponse<String> response = HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        System.out.println("EVIDENCE 5.3 " + response.statusCode() + " " + contentType + " " + response.body());
        return new Http(response.statusCode(), contentType, mapper.readTree(response.body()));
    }

    /** Every RFC 7807 member the handlers define, plus the media type. */
    private static void assertProblem(Http http, int status, String type, String title, String detailFragment, String analysisId) {
        assertThat(http.status()).isEqualTo(status);
        assertThat(http.contentType()).startsWith("application/problem+json");
        assertThat(http.body().get("type").asText()).isEqualTo(type);
        assertThat(http.body().get("title").asText()).isEqualTo(title);
        assertThat(http.body().get("status").asInt()).isEqualTo(status);
        assertThat(http.body().get("detail").asText()).contains(detailFragment).contains(analysisId);
        assertThat(http.body().get("analysisId").asText()).isEqualTo(analysisId);
    }

    private static final String NOT_FOUND_TYPE = "urn:problem-type:analysis-not-found";
    private static final String RESOLVED_TYPE = "urn:problem-type:analysis-already-resolved";

    // ── 200 ───────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("200: a PENDING analysis is dismissed; the body is {id, status}; the document and the published event agree")
    void dismissSucceeds() throws Exception {
        createPending();

        Http http = dismiss(ID, "operator dismissed");

        assertThat(http.status()).isEqualTo(200);
        assertThat(http.body().get("id").asText()).isEqualTo(ID);
        assertThat(http.body().get("status").asText()).isEqualTo("DISMISSED");
        AiAnalysisDocument doc = repository.findById(ID).orElseThrow();
        assertThat(doc.getStatus()).isEqualTo("DISMISSED");
        assertThat(doc.getResolutionReason()).isEqualTo("operator dismissed");
        assertThat(published).hasSize(1);
        assertThat(published.get(0).analysisId()).isEqualTo(ID);
        assertThat(published.get(0).newStatus()).isEqualTo("DISMISSED");
        assertThat(published.get(0).eventType()).isEqualTo("LIFECYCLE_CHANGE");
    }

    // ── 404 ───────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("404: an id that does not exist; RFC 7807 body complete; nothing created, nothing published")
    void unknownIdIs404() throws Exception {
        Http http = dismiss("ghost-pod-1785406530123", null);

        assertProblem(http, 404, NOT_FOUND_TYPE, "Analysis Not Found", "not found", "ghost-pod-1785406530123");
        assertThat(http.body().has("currentStatus")).isFalse();
        assertThat(repository.existsById("ghost-pod-1785406530123")).isFalse();
        assertThat(published).isEmpty();
    }

    @Test
    @DisplayName("S19, 404: the document disappears after the service read it and before the write; same 404 body; nothing is created; nothing is published")
    void documentDisappearsBetweenReadAndSaveIs404() throws Exception {
        createPending();
        hook.after.set(ordinal -> {
            if (ordinal == 1) {
                repository.deleteById(ID);          // the service has read it; now it is gone
            }
        });

        Http http = dismiss(ID, "too late");

        assertProblem(http, 404, NOT_FOUND_TYPE, "Analysis Not Found", "not found", ID);
        assertThat(repository.existsById(ID)).as("the dismissal must not recreate the document").isFalse();
        assertThat(repository.count()).isZero();
        assertThat(published).isEmpty();
    }

    // ── 409 ───────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("409: dismissing an already dismissed analysis; RFC 7807 body complete with currentStatus; the document is unchanged; one event only")
    void alreadyDismissedIs409() throws Exception {
        createPending();
        assertThat(dismiss(ID, "first").status()).isEqualTo(200);
        Instant firstResolvedAt = repository.findById(ID).orElseThrow().getResolvedAt();

        Http http = dismiss(ID, "second");

        assertProblem(http, 409, RESOLVED_TYPE, "Analysis Already Resolved", "already resolved", ID);
        assertThat(http.body().get("currentStatus").asText()).isEqualTo("DISMISSED");
        assertThat(http.body().get("detail").asText()).contains("DISMISSED");
        AiAnalysisDocument doc = repository.findById(ID).orElseThrow();
        assertThat(doc.getResolvedAt()).isEqualTo(firstResolvedAt);
        assertThat(doc.getResolutionReason()).isEqualTo("first");
        assertThat(published).hasSize(1);
    }

    @Test
    @DisplayName("S13, 409: a terminal status is written after the service's read and before the write; 409 with currentStatus REMEDIATED; the competitor's state is preserved; nothing is published")
    void terminalAppearsAfterTheServiceReadIs409() throws Exception {
        createPending();
        Instant competitorTime = Instant.parse("2026-07-30T10:30:00Z");
        hook.after.set(ordinal -> {
            if (ordinal == 1) {
                competitor().updateStatus(ID, AnalysisStatus.REMEDIATED, competitorTime, "remediated");
            }
        });

        Http http = dismiss(ID, "operator dismissed");

        assertProblem(http, 409, RESOLVED_TYPE, "Analysis Already Resolved", "already resolved", ID);
        assertThat(http.body().get("currentStatus").asText()).isEqualTo("REMEDIATED");
        AiAnalysisDocument doc = repository.findById(ID).orElseThrow();
        assertThat(doc.getStatus()).isEqualTo("REMEDIATED");
        assertThat(doc.getResolvedAt()).isEqualTo(competitorTime);
        assertThat(doc.getResolutionReason()).isEqualTo("remediated");
        assertThat(published).isEmpty();
    }

    @Test
    @DisplayName("S13, 409 with a REAL version conflict: the terminal status lands between the adapter's own read and its write; OpenSearch rejects the stale write and the request still ends in 409 without overwriting it")
    void terminalAppearsDuringTheWriteIs409() throws Exception {
        createPending();
        Instant competitorTime = Instant.parse("2026-07-30T10:30:00Z");
        hook.after.set(ordinal -> {
            if (ordinal == 2) {                     // 1 = the service's read, 2 = the adapter's read inside save()
                competitor().updateStatus(ID, AnalysisStatus.REMEDIATED, competitorTime, "remediated");
            }
        });

        Http http = dismiss(ID, "operator dismissed");

        assertProblem(http, 409, RESOLVED_TYPE, "Analysis Already Resolved", "already resolved", ID);
        assertThat(http.body().get("currentStatus").asText()).isEqualTo("REMEDIATED");
        assertThat(hook.reads.get()).as("service read, adapter read, one re-read after the version conflict").isEqualTo(3);
        AiAnalysisDocument doc = repository.findById(ID).orElseThrow();
        assertThat(doc.getStatus()).isEqualTo("REMEDIATED");
        assertThat(doc.getResolvedAt()).isEqualTo(competitorTime);
        assertThat(published).isEmpty();
    }
}
