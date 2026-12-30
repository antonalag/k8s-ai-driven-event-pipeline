package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.infrastructure.integration.OpenSearchClientTestSupport;
import com.platform.analyzer.infrastructure.integration.OpenSearchTestContainer;
import com.platform.analyzer.domain.exception.DocumentIdCollisionException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.springframework.data.elasticsearch.core.query.StringQuery;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Create-path verification of the persistence unit against a REAL OpenSearch (the minimal container-backed subset
 * needed to demonstrate idempotence, collision, terminal-state preservation and failure classification; the other
 * failure families and the lifecycle path are covered by their own integration tests). The production {@link OpenSearchAnalysisRepository} runs on the
 * service's real client stack.
 */
@Tag("integration")
@Testcontainers
@DisplayName("OpenSearchAnalysisRepository.saveIfAbsent against a real OpenSearch")
class OpenSearchAnalysisRepositoryCreateIT {

    @Container
    static final GenericContainer<?> OPENSEARCH = OpenSearchTestContainer.create();

    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final Instant SOURCE_TS = Instant.parse("2026-07-30T10:15:29.500Z");
    private static final String ID = "chaos-crashloop-pod-1785406530123";

    private static PersistableAnalysis analysis(String verdict) {
        return PersistableAnalysis.fromEvent(new AiAnalysisEvent(
                "chaos-crashloop-pod", "chaos-validation", verdict, "root cause",
                List.of("kubectl get pods"), List.of("describe_pod", "get_events"), true, "llama3.1",
                ANALYZED_AT, SOURCE_TS));
    }

    private static void withRepository(Consumer<Fixture> test) {
        OpenSearchClientTestSupport.runner(OpenSearchTestContainer.uri(OPENSEARCH), null, null, false).run(context -> {
            assertThat(context).hasNotFailed();
            ElasticsearchOperations operations = context.getBean(ElasticsearchOperations.class);
            IndexOperations indexOps = operations.indexOps(AiAnalysisDocument.class);
            if (indexOps.exists()) {
                indexOps.delete();
            }
            indexOps.createWithMapping();
            test.accept(new Fixture(operations, indexOps,
                    new OpenSearchAnalysisRepository(operations, mock(SpringDataAiAnalysisRepository.class))));
        });
    }

    private record Fixture(ElasticsearchOperations operations, IndexOperations indexOps, OpenSearchAnalysisRepository repository) {
        long count() {
            indexOps.refresh();
            return operations.count(new StringQuery("{\"match_all\":{}}"), AiAnalysisDocument.class);
        }

        AiAnalysisDocument stored() {
            return operations.get(ID, AiAnalysisDocument.class);
        }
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

    @Test
    @DisplayName("the same event delivered twice creates one document; the second delivery is a duplicate")
    void redeliveryDoesNotDuplicate() {
        withRepository(f -> {
            assertThat(f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE"))).isEqualTo(PersistenceOutcome.CREATED);
            assertThat(f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE"))).isEqualTo(PersistenceOutcome.DUPLICATE_IGNORED);
            assertThat(f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE"))).isEqualTo(PersistenceOutcome.DUPLICATE_IGNORED);

            assertThat(f.count()).isEqualTo(1);
            AiAnalysisDocument stored = f.stored();
            assertThat(stored.getId()).isEqualTo(ID);
            assertThat(stored.getStatus()).isEqualTo("PENDING");
            assertThat(stored.getAnalyzedAt().truncatedTo(ChronoUnit.MILLIS)).isEqualTo(ANALYZED_AT.truncatedTo(ChronoUnit.MILLIS));
            assertThat(stored.getSourceEventTimestamp()).isEqualTo(SOURCE_TS);
        });
    }

    @Test
    @DisplayName("two concurrent deliveries of the same event: exactly one CREATED, one DUPLICATE_IGNORED, one document")
    void concurrentDeliveriesCreateOneDocument() {
        withRepository(f -> {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<PersistenceOutcome>> results = List.of(
                        pool.submit(() -> { start.await(); return f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE")); }),
                        pool.submit(() -> { start.await(); return f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE")); }));
                start.countDown();
                List<PersistenceOutcome> outcomes = List.of(results.get(0).get(30, TimeUnit.SECONDS), results.get(1).get(30, TimeUnit.SECONDS));
                assertThat(outcomes).containsExactlyInAnyOrder(PersistenceOutcome.CREATED, PersistenceOutcome.DUPLICATE_IGNORED);
                assertThat(f.count()).isEqualTo(1);
            } catch (Exception e) {
                throw new AssertionError(e);
            } finally {
                pool.shutdownNow();
            }
        });
    }

    @Test
    @DisplayName("same id, different content: collision naming the field; the stored document is unchanged")
    void collisionIsDetectedAndNothingIsOverwritten() {
        withRepository(f -> {
            f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE"));

            assertThatThrownBy(() -> f.repository().saveIfAbsent(analysis("HEALTHY")))
                    .isInstanceOfSatisfying(DocumentIdCollisionException.class, e -> {
                        assertThat(e.getDocumentId()).isEqualTo(ID);
                        assertThat(e.getDifferingFields()).containsExactly("verdict");
                    });

            assertThat(f.count()).isEqualTo(1);
            assertThat(f.stored().getVerdict()).isEqualTo("CRITICAL_FAILURE");
        });
    }

    @Test
    @DisplayName("a DISMISSED document never goes back to PENDING when its event is redelivered; its lifecycle fields are untouched")
    void dismissedDocumentIsNeverReverted() {
        withRepository(f -> {
            f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE"));
            // arrangement: the document was dismissed (what the lifecycle path writes)
            AiAnalysisDocument dismissed = f.stored();
            Instant resolvedAt = Instant.parse("2026-07-30T10:20:00.250Z");
            dismissed.setStatus("DISMISSED");
            dismissed.setResolvedAt(resolvedAt);
            dismissed.setResolutionReason("operator dismissed");
            f.operations().save(dismissed);

            for (int redelivery = 0; redelivery < 3; redelivery++) {
                assertThat(f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE"))).isEqualTo(PersistenceOutcome.DUPLICATE_IGNORED);
            }

            AiAnalysisDocument after = f.stored();
            assertThat(after.getStatus()).isEqualTo("DISMISSED");
            assertThat(after.getResolvedAt()).isEqualTo(resolvedAt);
            assertThat(after.getResolutionReason()).isEqualTo("operator dismissed");
            assertThat(f.count()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("a write-blocked index (real 403 cluster_block_exception) is a transient failure with the original failure as cause; nothing is created")
    void clusterBlockIsTransient() {
        withRepository(f -> {
            blockWrites(true);
            try {
                assertThatThrownBy(() -> f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE")))
                        .isInstanceOf(TransientPersistenceException.class)
                        .satisfies(e -> {
                            OpenSearchFailureClassifier.Classification c = OpenSearchFailureClassifier.classify(e.getCause());
                            assertThat(c.httpStatus()).isEqualTo(403);
                            assertThat(c.errorType()).isEqualTo("cluster_block_exception");
                        });
            } finally {
                blockWrites(false);
            }
            assertThat(f.count()).isZero();
            // once the block is lifted the same event can be persisted (the failure left no residue)
            assertThat(f.repository().saveIfAbsent(analysis("CRITICAL_FAILURE"))).isEqualTo(PersistenceOutcome.CREATED);
        });
    }

    @Test
    @DisplayName("wiring: with the service's repository configuration the port bean is the new adapter and works through it")
    void adapterIsWiredLikeInTheService() {
        OpenSearchClientTestSupport.runner(OpenSearchTestContainer.uri(OPENSEARCH), null, null, false)
                .withPropertyValues("platform.storage.type=opensearch")
                .withUserConfiguration(com.platform.analyzer.infrastructure.config.bean.OpenSearchRepositoryConfig.class,
                        OpenSearchAnalysisRepository.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort port =
                            context.getBean(com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort.class);
                    assertThat(port).isInstanceOf(OpenSearchAnalysisRepository.class);
                    String pod = "wiring-pod";
                    PersistableAnalysis wired = PersistableAnalysis.fromEvent(new AiAnalysisEvent(
                            pod, "ns", "HEALTHY", "r", List.of(), List.of(), false, "m",
                            Instant.parse("2026-07-30T10:15:30.123456789Z"), null));
                    assertThat(port.saveIfAbsent(wired)).isEqualTo(PersistenceOutcome.CREATED);
                    assertThat(port.saveIfAbsent(wired)).isEqualTo(PersistenceOutcome.DUPLICATE_IGNORED);
                    // reads still go through the Spring Data repository of the same configuration
                    assertThat(port.findByVerdict("HEALTHY")).isNotNull();
                });
    }
}
