package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 4.1b: the per-listener {@code value.deserializer=ByteArrayDeserializer} override coexists with the
 * application's global JSON consumer settings (application.properties is loaded), through a real Kafka broker
 * ({@code spring-kafka-test}, in process, no Docker). Events are produced by the application's real
 * {@code JsonSerializer} configuration; the repository port is a recording stub.
 */
@SpringBootTest(
        classes = AiAnalysisStorageConsumerKafkaTest.Config.class,
        properties = {
                "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
                "spring.kafka.listener.auto-startup=true",
                "spring.kafka.consumer.auto-offset-reset=earliest",
                "platform.messaging.type=kafka"})
@EmbeddedKafka(partitions = 1, topics = "ai-analysis-events")
@DisplayName("AiAnalysisStorageConsumer through Kafka (task 4.1b)")
class AiAnalysisStorageConsumerKafkaTest {

    static final BlockingQueue<PersistableAnalysis> RECEIVED = new LinkedBlockingQueue<>();

    @Configuration
    @EnableKafka
    @ImportAutoConfiguration(KafkaAutoConfiguration.class)
    @Import(AiAnalysisStorageConsumer.class)
    static class Config {
        @Bean
        AiAnalysisRepositoryPort repository() {
            return new AiAnalysisRepositoryPort() {
                @Override
                public PersistenceOutcome saveIfAbsent(PersistableAnalysis analysis) {
                    RECEIVED.add(analysis);
                    return PersistenceOutcome.CREATED;
                }

                @Override
                public List<AiAnalysis> findByPodName(String podName) {
                    return List.of();
                }

                @Override
                public List<AiAnalysis> findByVerdict(String verdict) {
                    return List.of();
                }
            };
        }
    }

    @Autowired
    private KafkaTemplate<String, Object> kafkaTemplate;

    private static AiAnalysisEvent event(String podName, Instant analyzedAt) {
        return new AiAnalysisEvent(podName, "ns", "CRITICAL_FAILURE", "root cause", List.of("kubectl get pods"),
                List.of("describe_pod"), true, "llama3.1", analyzedAt, Instant.parse("2026-07-30T10:15:29.500Z"));
    }

    @Test
    @DisplayName("analysis events produced by the real serializer arrive with exact timestamps; the lifecycle event on the same topic is skipped")
    void analysisArrivesExactAndLifecycleIsSkipped() throws Exception {
        Instant exact = Instant.parse("2026-07-30T10:15:30.123456789Z");
        Instant boundary = Instant.parse("2026-07-30T10:15:30.123999999Z");

        kafkaTemplate.send("ai-analysis-events", "pod-a", new AnalysisLifecycleEvent(
                "pod-a-1", "pod-a", "ns", "PENDING", "DISMISSED", "reason",
                Instant.parse("2026-07-30T10:20:00.250Z"), "LIFECYCLE_CHANGE")).get(10, TimeUnit.SECONDS);
        kafkaTemplate.send("ai-analysis-events", "pod-a", event("pod-a", exact)).get(10, TimeUnit.SECONDS);
        kafkaTemplate.send("ai-analysis-events", "pod-b", event("pod-b", boundary)).get(10, TimeUnit.SECONDS);

        PersistableAnalysis first = RECEIVED.poll(30, TimeUnit.SECONDS);
        PersistableAnalysis second = RECEIVED.poll(30, TimeUnit.SECONDS);

        assertThat(first).as("first analysis event").isNotNull();
        assertThat(first.analyzedAt()).isEqualTo(exact);
        assertThat(first.id().value()).isEqualTo("pod-a-1785406530123");
        assertThat(second).as("second analysis event").isNotNull();
        assertThat(second.analyzedAt()).isEqualTo(boundary);
        assertThat(second.id().value()).isEqualTo("pod-b-1785406530123");
        // the lifecycle event (sent first) created nothing
        assertThat(RECEIVED.poll(2, TimeUnit.SECONDS)).isNull();
    }
}
