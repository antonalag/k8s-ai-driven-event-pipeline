package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.platform.analyzer.domain.model.entity.AnalysisLifecycle;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent;
import com.platform.analyzer.domain.model.valueobject.LifecycleUpdateResult;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.domain.port.outbound.AnalysisLifecycleRepositoryPort;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.AiAnalysisDocument;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchAnalysisRepository;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchLifecycleRepositoryAdapter;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.SpringDataAiAnalysisRepository;
import com.platform.analyzer.infrastructure.config.bean.KafkaErrorHandlerConfig;
import com.platform.analyzer.infrastructure.config.bean.OpenSearchRepositoryConfig;
import com.platform.analyzer.infrastructure.integration.OpenSearchTestContainer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.opensearch.spring.boot.autoconfigure.OpenSearchRestClientAutoConfiguration;
import org.opensearch.spring.boot.autoconfigure.OpenSearchRestHighLevelClientAutoConfiguration;
import org.opensearch.spring.boot.autoconfigure.data.OpenSearchDataAutoConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Task 5.4 (scenarios S10, S16): processing order and replay of lifecycle events with the REAL pieces: an in-process
 * Kafka broker ({@code spring-kafka-test}), a real OpenSearch (Testcontainers), the real {@code AiAnalysisStorageConsumer}
 * and {@code AnalysisLifecycleConsumer} in their own consumer groups, the real adapters and the real, unchanged
 * {@code KafkaErrorHandlerConfig}. Group start order is controlled by starting each listener container individually.
 * Nothing simulates the ordering: the topic really holds the analysis event and its lifecycle event, and two
 * independent groups read them.
 *
 * <p>Requirement 11.1: these tests do NOT assert retry counts, backoff timings or dead-letter contents. "The group gave
 * up on the record" is observed only as its committed offset moving past the record while nothing was written; the
 * explicit replay is an offset reset of {@code ai-lifecycle-group}, the procedure named by task 5.4.
 *
 * <p>This is evidence of behavior within the initial retry window and of the explicit replay path. It is NOT proof
 * that the two groups are synchronized: nothing in the system orders one group relative to the other.
 */
@Tag("integration")
@Testcontainers
@SpringBootTest(
        classes = LifecycleReplayOrderIT.Config.class,
        properties = {
                "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
                "spring.kafka.listener.auto-startup=false",
                "spring.kafka.consumer.auto-offset-reset=earliest",
                "platform.messaging.type=kafka"})
@EmbeddedKafka(partitions = 1, topics = "ai-analysis-events")
@DisplayName("Lifecycle replay and group order on real Kafka and real OpenSearch (task 5.4)")
class LifecycleReplayOrderIT {

    private static final String TOPIC = "ai-analysis-events";

    @Container
    static final GenericContainer<?> OPENSEARCH = OpenSearchTestContainer.create();

    @DynamicPropertySource
    static void openSearch(DynamicPropertyRegistry registry) {
        registry.add("opensearch.uris", () -> OpenSearchTestContainer.uri(OPENSEARCH));
    }

    /** One recorded call to the lifecycle port made by the real consumer. */
    record Call(String id, AnalysisStatus status, LifecycleUpdateOutcome outcome) { }

    static final List<Call> CALLS = new CopyOnWriteArrayList<>();

    @Configuration
    @EnableKafka
    @ImportAutoConfiguration({KafkaAutoConfiguration.class, OpenSearchRestClientAutoConfiguration.class,
            OpenSearchRestHighLevelClientAutoConfiguration.class, OpenSearchDataAutoConfiguration.class})
    @Import({AiAnalysisStorageConsumer.class, AnalysisLifecycleConsumer.class, KafkaErrorHandlerConfig.class,
            OpenSearchRepositoryConfig.class, OpenSearchAnalysisRepository.class})
    static class Config {
        /** The real adapter, observed: every updateStatus the real consumer makes is recorded with its outcome. */
        @Bean
        AnalysisLifecycleRepositoryPort lifecycleRepository(SpringDataAiAnalysisRepository repository) {
            OpenSearchLifecycleRepositoryAdapter real = new OpenSearchLifecycleRepositoryAdapter(repository);
            return new AnalysisLifecycleRepositoryPort() {
                @Override
                public java.util.Optional<AnalysisLifecycle> findById(String id) {
                    return real.findById(id);
                }

                @Override
                public void save(AnalysisLifecycle lifecycle) {
                    real.save(lifecycle);
                }

                @Override
                public LifecycleUpdateResult updateStatus(String id, AnalysisStatus newStatus, Instant resolvedAt, String reason) {
                    LifecycleUpdateResult result = real.updateStatus(id, newStatus, resolvedAt, reason);
                    CALLS.add(new Call(id, newStatus, result.outcome()));
                    return result;
                }
            };
        }
    }

    @Autowired
    private KafkaTemplate<String, Object> kafka;
    @Autowired
    private KafkaListenerEndpointRegistry registry;
    @Autowired
    private EmbeddedKafkaBroker broker;
    @Autowired
    private SpringDataAiAnalysisRepository repository;
    @Autowired
    private ElasticsearchOperations operations;

    @BeforeEach
    void clean() {
        repository.deleteAll();
        CALLS.clear();
    }

    @AfterEach
    void stopGroups() {
        registry.getListenerContainers().forEach(MessageListenerContainer::stop);
    }

    private static AiAnalysisEvent analysis(String pod, Instant analyzedAt) {
        return new AiAnalysisEvent(pod, "chaos-validation", "CRITICAL_FAILURE", "root cause",
                List.of("kubectl get pods"), List.of("describe_pod"), true, "llama3.1", analyzedAt, null);
    }

    private static AnalysisLifecycleEvent dismissed(String id, String pod) {
        return new AnalysisLifecycleEvent(id, pod, "chaos-validation", "PENDING", "DISMISSED", "operator",
                Instant.parse("2026-07-30T11:00:00Z"), "LIFECYCLE_CHANGE");
    }

    private static String idOf(AiAnalysisEvent event) {
        return PersistableAnalysis.fromEvent(event).id().value();
    }

    private void start(String groupId) {
        container(groupId).start();
    }

    private List<Call> callsFor(String id) {
        return CALLS.stream().filter(c -> c.id().equals(id)).toList();
    }

    private AiAnalysisDocument document(String id) {
        return repository.findById(id).orElse(null);
    }

    // ── Phase A: the analysis arrives within the retry window ─────────────────

    @Test
    @DisplayName("S10 within the window: lifecycle group first, TARGET_NOT_FOUND is retried, the storage group creates the document, the retry is APPLIED")
    void lifecycleBeforeAnalysisWithinWindow() throws Exception {
        AiAnalysisEvent event = analysis("replay-window-pod", Instant.parse("2026-07-30T10:15:30.123456789Z"));
        String id = idOf(event);
        kafka.send(TOPIC, id, event).get();                       // offset n: the analysis
        kafka.send(TOPIC, id, dismissed(id, event.podName())).get(); // offset n+1: its lifecycle event

        start("ai-lifecycle-group");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(callsFor(id)).extracting(Call::outcome).contains(LifecycleUpdateOutcome.TARGET_NOT_FOUND));
        assertThat(document(id)).as("the storage group has not started: no document").isNull();

        start("ai-storage-group");                                 // inside the ~15 s window
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(callsFor(id)).extracting(Call::outcome).contains(LifecycleUpdateOutcome.APPLIED));

        AiAnalysisDocument stored = document(id);
        assertThat(stored.getStatus()).isEqualTo("DISMISSED");
        assertThat(stored.getResolutionReason()).isEqualTo("operator");
        List<Call> calls = callsFor(id);
        assertThat(calls.get(0).outcome()).isEqualTo(LifecycleUpdateOutcome.TARGET_NOT_FOUND);
        assertThat(calls.get(calls.size() - 1).outcome()).isEqualTo(LifecycleUpdateOutcome.APPLIED);
        System.out.println("EVIDENCE 5.4 window: calls=" + calls.stream().map(c -> c.outcome().name()).toList()
                + " finalStatus=" + stored.getStatus());
    }

    // ── Phase B: the analysis arrives after the window; explicit replay by group reset ──

    @Test
    @DisplayName("S10 beyond the window: the lifecycle group gives up on the record (its committed offset moves past it, nothing written); after the analysis is stored, an explicit reset of ai-lifecycle-group replays it and it is APPLIED")
    void lifecycleBeforeAnalysisBeyondWindowThenReplay() throws Exception {
        AiAnalysisEvent event = analysis("replay-late-pod", Instant.parse("2026-07-30T10:20:30.987654321Z"));
        String id = idOf(event);
        kafka.send(TOPIC, id, event).get();
        long lifecycleOffset = kafka.send(TOPIC, id, dismissed(id, event.podName())).get().getRecordMetadata().offset();
        TopicPartition partition = new TopicPartition(TOPIC, 0);

        start("ai-lifecycle-group");                               // the storage group stays stopped
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() ->
                assertThat(committed("ai-lifecycle-group", partition)).isGreaterThan(lifecycleOffset));
        // The group moved past the record without applying it: no document, and the port never returned APPLIED.
        assertThat(document(id)).isNull();
        assertThat(callsFor(id)).isNotEmpty()
                .allMatch(c -> c.outcome() == LifecycleUpdateOutcome.TARGET_NOT_FOUND);

        start("ai-storage-group");                                 // the analysis is finally stored
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(document(id)).isNotNull());
        assertThat(document(id).getStatus()).isEqualTo("PENDING");

        // Explicit operator replay: stop the lifecycle group, reset its offset to the lifecycle record, restart.
        container("ai-lifecycle-group").stop();
        await().atMost(Duration.ofSeconds(30)).until(() -> !container("ai-lifecycle-group").isRunning());
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", broker.getBrokersAsString()))) {
            admin.alterConsumerGroupOffsets("ai-lifecycle-group",
                    Map.of(partition, new OffsetAndMetadata(lifecycleOffset))).all().get();
        }
        int callsBeforeReplay = callsFor(id).size();
        start("ai-lifecycle-group");
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(callsFor(id).stream().skip(callsBeforeReplay).map(Call::outcome))
                        .contains(LifecycleUpdateOutcome.APPLIED));
        AiAnalysisDocument stored = document(id);
        assertThat(stored.getStatus()).isEqualTo("DISMISSED");
        assertThat(stored.getResolutionReason()).isEqualTo("operator");
        System.out.println("EVIDENCE 5.4 beyond-window: committedPast=" + lifecycleOffset
                + " documentBeforeStorage=absent outcomesBeforeReplay=TARGET_NOT_FOUND only"
                + " afterGroupReset=APPLIED finalStatus=" + stored.getStatus());
    }

    private MessageListenerContainer container(String groupId) {
        return registry.getListenerContainers().stream()
                .filter(c -> groupId.equals(c.getGroupId())).findFirst().orElseThrow();
    }

    private long committed(String groupId, TopicPartition partition) throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", broker.getBrokersAsString()))) {
            OffsetAndMetadata offset = admin.listConsumerGroupOffsets(groupId).partitionsToOffsetAndMetadata().get()
                    .get(partition);
            return offset == null ? -1 : offset.offset();
        }
    }

    // ── S16 on real fixtures through the real listeners ───────────────────────

    @Test
    @DisplayName("S16: the lifecycle group ignores analysis events and the storage group creates nothing from lifecycle events")
    void eachGroupIgnoresTheOtherKind() throws Exception {
        AiAnalysisEvent first = analysis("s16-first-pod", Instant.parse("2026-07-30T12:00:00.111222333Z"));
        AiAnalysisEvent second = analysis("s16-second-pod", Instant.parse("2026-07-30T12:01:00.444555666Z"));
        String firstId = idOf(first);
        String secondId = idOf(second);
        String ghostId = "s16-ghost-pod-1";

        // storage group: lifecycle event (for an id that has no analysis) comes BEFORE the second analysis
        kafka.send(TOPIC, firstId, first).get();
        kafka.send(TOPIC, ghostId, dismissed(ghostId, "s16-ghost-pod")).get();
        kafka.send(TOPIC, secondId, second).get();
        start("ai-storage-group");
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(document(secondId)).isNotNull());
        operations.indexOps(AiAnalysisDocument.class).refresh();
        assertThat(repository.count()).as("only the two analyses; the lifecycle event created no document").isEqualTo(2);
        assertThat(document(ghostId)).isNull();

        // lifecycle group: the analysis events come BEFORE a marker lifecycle event on the same partition
        CALLS.clear();
        String markerId = "s16-marker-pod-1";
        kafka.send(TOPIC, markerId, dismissed(markerId, "s16-marker-pod")).get();
        start("ai-lifecycle-group");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(callsFor(markerId)).isNotEmpty());
        assertThat(CALLS).as("only lifecycle events reached updateStatus (analysis events were skipped)")
                .allMatch(c -> c.id().equals(markerId) || c.id().equals(ghostId));
        assertThat(callsFor(firstId)).isEmpty();
        assertThat(callsFor(secondId)).isEmpty();
        assertThat(document(firstId).getStatus()).isEqualTo("PENDING");
        assertThat(document(secondId).getStatus()).isEqualTo("PENDING");
        System.out.println("EVIDENCE 5.4 S16: documents=" + repository.count() + " updateStatus ids="
                + CALLS.stream().map(Call::id).distinct().toList());
    }
}
