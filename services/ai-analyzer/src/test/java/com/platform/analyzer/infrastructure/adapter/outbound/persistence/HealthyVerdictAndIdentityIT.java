package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.AiAnalysisView;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.domain.model.valueobject.RemediationResult;
import com.platform.analyzer.domain.port.outbound.RemediationPort;
import com.platform.analyzer.domain.service.RemediationOrchestrator;
import com.platform.analyzer.infrastructure.adapter.inbound.web.dto.AiAnalysisResponse;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationVerdictMetrics;
import com.platform.analyzer.infrastructure.config.bean.OpenSearchRepositoryConfig;
import com.platform.analyzer.infrastructure.integration.LogCapture;
import com.platform.analyzer.infrastructure.integration.OpenSearchClientTestSupport;
import com.platform.analyzer.infrastructure.integration.OpenSearchTestContainer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Task 5.1 (remaining criteria) against a real OpenSearch:
 * <ul>
 *   <li>S14 (+ S23/S26 on real storage): the local {@code HEALTHY} verdict of the remediation route is created,
 *       a repeat is a duplicate, a different content with the same identity is a collision that is visible and
 *       does not change the remediation, and a real write block is a transient failure that is visible and
 *       leaves nothing behind;</li>
 *   <li>IT-5 (closes V3): {@code analyzedAt} round trip at millisecond precision and the identifier the UI derives
 *       from the API's {@code analyzedAt} equals the stored {@code _id}.</li>
 * </ul>
 */
@Tag("integration")
@Testcontainers
@DisplayName("Route L and identity round trip against a real OpenSearch (task 5.1)")
class HealthyVerdictAndIdentityIT {

    @Container
    static final GenericContainer<?> OPENSEARCH = OpenSearchTestContainer.create();

    private static final Instant NOW = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final String HEALTHY_ID = "payment-remediated-resolved-1785406530123";

    private record Fixture(ElasticsearchOperations operations, IndexOperations indexOps,
                           OpenSearchAnalysisRepository repository, SpringDataAiAnalysisRepository springData,
                           ObjectMapper bootMapper) {
        long count() {
            indexOps.refresh();
            return springData.count();
        }
    }

    private static void withFixture(Consumer<Fixture> test) {
        OpenSearchClientTestSupport.runner(OpenSearchTestContainer.uri(OPENSEARCH), null, null, false)
                .withPropertyValues("platform.storage.type=opensearch")
                .withUserConfiguration(OpenSearchRepositoryConfig.class, OpenSearchAnalysisRepository.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ElasticsearchOperations operations = context.getBean(ElasticsearchOperations.class);
                    IndexOperations indexOps = operations.indexOps(AiAnalysisDocument.class);
                    if (indexOps.exists()) {
                        indexOps.delete();
                    }
                    indexOps.createWithMapping();
                    test.accept(new Fixture(operations, indexOps, context.getBean(OpenSearchAnalysisRepository.class),
                            context.getBean(SpringDataAiAnalysisRepository.class), context.getBean(ObjectMapper.class)));
                });
    }

    private static void blockWrites(boolean on) {
        try {
            HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                            URI.create(OpenSearchTestContainer.uri(OPENSEARCH) + "/ai-analysis-reports/_settings"))
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString("{\"index.blocks.write\":" + on + "}")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ── S14: route L on real storage ──────────────────────────────────────────

    private static RemediationOrchestrator orchestrator(OpenSearchAnalysisRepository repository, Clock clock,
                                                        SimpleMeterRegistry registry) {
        RemediationPort port = mock(RemediationPort.class);
        RemediationResult success = new RemediationResult.Success("restart_deployment", Instant.parse("2026-01-01T00:00:00Z"), Map.of());
        when(port.restartDeployment(any())).thenReturn(success);
        when(port.scaleDeployment(any())).thenReturn(
                new RemediationResult.Success("scale_deployment", Instant.parse("2026-01-01T00:00:00Z"), Map.of()));
        return new RemediationOrchestrator(port, repository, clock, new MicrometerRemediationVerdictMetrics(registry),
                new MicrometerRemediationMetrics(new SimpleMeterRegistry()));
    }

    private static double counter(SimpleMeterRegistry registry, String failureClass) {
        return registry.find("pipeline.remediation.verdict.persistence.failures").tag("failure_class", failureClass).counter().count();
    }

    @Test
    @DisplayName("S14: HEALTHY verdict created, repeat is a duplicate, different content with the same identity is a visible collision, a write block is a visible transient failure; the remediation result never changes")
    void healthyVerdictOnRealStorage() {
        withFixture(f -> {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            Clock fixed = Clock.fixed(NOW, ZoneOffset.UTC);
            RemediationOrchestrator orchestrator = orchestrator(f.repository(), fixed, registry);
            UUID correlation = UUID.randomUUID();

            // created
            RemediationResult first = orchestrator.execute("restart_deployment", correlation, "payment", "prod", null, null, null);
            assertThat(first).isInstanceOf(RemediationResult.Success.class);
            assertThat(f.count()).isEqualTo(1);
            AiAnalysisDocument stored = f.springData().findById(HEALTHY_ID).orElseThrow();
            assertThat(stored.getVerdict()).isEqualTo("HEALTHY");
            assertThat(stored.getSourceEventTimestamp()).isNull();
            assertThat(stored.getRootCauseAnalysis()).contains("restart_deployment");

            // same content, same identity: duplicate, not a failure
            try (LogCapture logs = new LogCapture(RemediationOrchestrator.class)) {
                assertThat(orchestrator.execute("restart_deployment", correlation, "payment", "prod", null, null, null))
                        .isInstanceOf(RemediationResult.Success.class);
                assertThat(logs.events(Level.ERROR)).isEmpty();
                assertThat(logs.messages(Level.INFO)).anyMatch(m -> m.contains("DUPLICATE_IGNORED"));
            }
            assertThat(f.count()).isEqualTo(1);

            // different content, same identity: collision, visible, remediation unchanged, stored document untouched
            try (LogCapture logs = new LogCapture(RemediationOrchestrator.class)) {
                RemediationResult colliding = orchestrator.execute("scale_deployment", correlation, "payment", "prod", 3, null, null);
                assertThat(colliding).isInstanceOf(RemediationResult.Success.class);
                List<String> errors = logs.messages(Level.ERROR);
                assertThat(errors).hasSize(1);
                assertThat(errors.get(0)).contains("\"event\":\"healthy_verdict_persistence_failed\"", "\"failureClass\":\"collision\"",
                        "\"autoRecovery\":\"none\"", "\"analysisId\":\"" + HEALTHY_ID + "\"");
            }
            assertThat(counter(registry, "collision")).isEqualTo(1);
            assertThat(f.springData().findById(HEALTHY_ID).orElseThrow().getRootCauseAnalysis()).contains("restart_deployment");
            assertThat(f.count()).isEqualTo(1);

            // real write block: transient, visible, nothing created, remediation unchanged, no recovery
            Clock later = Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC);
            RemediationOrchestrator blocked = orchestrator(f.repository(), later, registry);
            blockWrites(true);
            try (LogCapture logs = new LogCapture(RemediationOrchestrator.class)) {
                RemediationResult result = blocked.execute("restart_deployment", correlation, "payment", "prod", null, null, null);
                assertThat(result).isInstanceOf(RemediationResult.Success.class);
                List<String> errors = logs.messages(Level.ERROR);
                assertThat(errors).hasSize(1);
                assertThat(errors.get(0)).contains("\"failureClass\":\"transient\"", "\"autoRecovery\":\"none\"",
                        "\"analysisId\":\"payment-remediated-resolved-1785406590123\"");
            } finally {
                blockWrites(false);
            }
            assertThat(counter(registry, "transient")).isEqualTo(1);
            assertThat(f.springData().existsById("payment-remediated-resolved-1785406590123")).as("no recovery: nothing was created").isFalse();
            assertThat(f.count()).isEqualTo(1);
            // and nothing in the system recreates it afterwards
            assertThat(f.springData().existsById("payment-remediated-resolved-1785406590123")).isFalse();
        });
    }

    // ── IT-5: analyzedAt round trip and the identifier the UI derives ──────────

    private static AiAnalysisEvent event(String pod, Instant analyzedAt) {
        return new AiAnalysisEvent(pod, "chaos-validation", "CRITICAL_FAILURE", "root cause", List.of("kubectl get pods"),
                List.of("describe_pod"), true, "llama3.1", analyzedAt, Instant.parse("2026-07-30T10:15:29.500Z"));
    }

    private static boolean nodeAvailable() {
        try {
            Process p = new ProcessBuilder("node", "--version").redirectErrorStream(true).start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    private static long jsEpochMillis(String iso) {
        try {
            Process p = new ProcessBuilder("node", "-e", "process.stdout.write(String(new Date(process.argv[1]).getTime()))", iso)
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            assertThat(p.waitFor(10, TimeUnit.SECONDS)).isTrue();
            return Long.parseLong(out);
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("IT-5 (closes V3): stored analyzedAt keeps millisecond precision; the id the UI derives from the API's analyzedAt (podName-epochMillis, as AnalysisCard.deriveAnalysisId) equals the stored _id")
    void analyzedAtRoundTripAndUiDerivedId() {
        withFixture(f -> {
            Instant[] instants = {
                    Instant.parse("2026-07-30T10:15:30.123456789Z"),   // nanoseconds
                    Instant.parse("2026-07-30T10:15:31.123999999Z"),   // 1 ns below a millisecond edge
                    Instant.parse("2026-07-30T10:15:32.124000000Z"),   // exactly on the edge
                    Instant.parse("2026-07-30T10:15:33.000000001Z")};  // whole second plus 1 ns
            boolean node = nodeAvailable();
            OpenSearchAnalysisQueryAdapter query = new OpenSearchAnalysisQueryAdapter(f.springData());
            for (int i = 0; i < instants.length; i++) {
                Instant analyzedAt = instants[i];
                String pod = "roundtrip-" + i + "-app-abc123-xyz99";
                PersistableAnalysis persistable = PersistableAnalysis.fromEvent(event(pod, analyzedAt));
                f.repository().saveIfAbsent(persistable);
                String id = pod + "-" + analyzedAt.toEpochMilli();
                assertThat(persistable.id().value()).isEqualTo(id);

                // stored: the document read back keeps the instant to the millisecond (and the id is the stored _id)
                AiAnalysisDocument stored = f.springData().findById(id).orElseThrow();
                assertThat(stored.getId()).isEqualTo(id);
                assertThat(stored.getAnalyzedAt().toEpochMilli()).isEqualTo(analyzedAt.toEpochMilli());
                System.out.println("EVIDENCE IT-5 analyzedAt=" + analyzedAt + " stored=" + stored.getAnalyzedAt());

                // API: the view the controller returns, serialized with the application's own Jackson configuration
                f.indexOps().refresh();                       // searches see only refreshed documents
                AiAnalysisView view = query.findByPodName(pod).stream().findFirst().orElseThrow();
                JsonNode json = f.bootMapper().valueToTree(AiAnalysisResponse.from(view));
                String iso = json.get("analyzedAt").asText();
                System.out.println("EVIDENCE IT-5 API analyzedAt='" + iso + "'");
                assertThat(json.get("analyzedAt").isTextual()).as("the API writes analyzedAt as ISO-8601 text").isTrue();
                String uiId = pod + "-" + Instant.parse(iso).toEpochMilli();      // Date.parse floors to ms, as toEpochMilli
                assertThat(uiId).isEqualTo(id);
                if (node) {
                    assertThat(pod + "-" + jsEpochMillis(iso)).as("UI derivation executed by node").isEqualTo(id);
                }
            }
            System.out.println("EVIDENCE IT-5 UI derivation executed by node: " + node);
        });
    }
}
