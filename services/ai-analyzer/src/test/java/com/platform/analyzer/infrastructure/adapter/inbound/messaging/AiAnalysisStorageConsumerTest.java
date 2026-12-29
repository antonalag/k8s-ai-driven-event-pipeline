package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.platform.analyzer.domain.exception.DocumentIdCollisionException;
import com.platform.analyzer.domain.exception.InvalidAnalysisEventException;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.PersistenceAccessDeniedException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.AnalysisId;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.support.serializer.JsonDeserializer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Task 4.2 (scenarios S16, S29 at the listener): the storage listener with the real serializer fixtures of task 1.2.
 * The listener never swallows a failure and keeps the timestamp and the id of the direct path exactly.
 */
@DisplayName("AiAnalysisStorageConsumer (tasks 4.1b and 4.2)")
class AiAnalysisStorageConsumerTest {

    private AiAnalysisRepositoryPort repository;
    private AiAnalysisStorageConsumer consumer;

    @BeforeEach
    void setUp() {
        repository = mock(AiAnalysisRepositoryPort.class);
        consumer = new AiAnalysisStorageConsumer(repository);
    }

    private static byte[] fixture(String name) throws IOException {
        try (InputStream in = AiAnalysisStorageConsumerTest.class.getResourceAsStream("/fixtures/wire/" + name)) {
            assertThat(in).as("fixture %s", name).isNotNull();
            return in.readAllBytes();
        }
    }

    private static byte[] withAnalyzedAt(String literal) throws IOException {
        return new String(fixture("ai-analysis-event.json"), StandardCharsets.UTF_8)
                .replace("\"analyzedAt\":1785406530.123456789", literal).getBytes(StandardCharsets.UTF_8);
    }

    private PersistableAnalysis persisted() {
        ArgumentCaptor<PersistableAnalysis> captor = ArgumentCaptor.forClass(PersistableAnalysis.class);
        verify(repository).saveIfAbsent(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("an analysis payload is persisted with the exact analyzedAt (nine digits), sourceEventTimestamp and id of the event")
    void analysisPayloadIsPersistedExactly() throws IOException {
        when(repository.saveIfAbsent(any())).thenReturn(PersistenceOutcome.CREATED);

        consumer.onAnalysisEvent(fixture("ai-analysis-event.json"));

        PersistableAnalysis persistable = persisted();
        assertThat(persistable.analyzedAt()).isEqualTo(Instant.parse("2026-07-30T10:15:30.123456789Z"));
        assertThat(persistable.sourceEventTimestamp()).isEqualTo(Instant.parse("2026-07-30T10:15:29.500Z"));
        assertThat(persistable.id().value()).isEqualTo("chaos-crashloop-pod-1785406530123");
        assertThat(persistable.analysis().verdict()).isEqualTo("CRITICAL_FAILURE");
        assertThat(persistable.analysis().mcpToolsUsed()).containsExactly("describe_pod", "get_events");
        assertThat(persistable.analysis().modelUsed()).isEqualTo("llama3.1");
    }

    @Test
    @DisplayName("S29 at the listener: for 1785406530.123999999 the id equals the direct path's (…123), not the double path's (…124)")
    void boundaryTimestampKeepsTheDirectPathId() throws IOException {
        byte[] payload = withAnalyzedAt("\"analyzedAt\":1785406530.123999999");
        when(repository.saveIfAbsent(any())).thenReturn(PersistenceOutcome.CREATED);

        consumer.onAnalysisEvent(payload);

        JsonDeserializer<AiAnalysisEvent> direct = new JsonDeserializer<>();
        direct.configure(Map.of("spring.json.value.default.type", AiAnalysisEvent.class.getName(),
                "spring.json.use.type.headers", false, "spring.json.trusted.packages", "*"), false);
        AiAnalysisEvent viaDirectPath = direct.deserialize("ai-analysis-events", new RecordHeaders(), payload);

        PersistableAnalysis persistable = persisted();
        assertThat(persistable.analyzedAt()).isEqualTo(viaDirectPath.analyzedAt())
                .isEqualTo(Instant.parse("2026-07-30T10:15:30.123999999Z"));
        assertThat(persistable.id()).isEqualTo(AnalysisId.of(viaDirectPath.podName(), viaDirectPath.analyzedAt()));
        assertThat(persistable.id().value()).isEqualTo("chaos-crashloop-pod-1785406530123");
    }

    @Test
    @DisplayName("S16: a lifecycle payload, and any payload with a non-null eventType, creates nothing")
    void lifecyclePayloadIsSkipped() throws IOException {
        consumer.onAnalysisEvent(fixture("analysis-lifecycle-event.json"));
        consumer.onAnalysisEvent("{\"podName\":\"p\",\"eventType\":\"SOMETHING_ELSE\"}".getBytes(StandardCharsets.UTF_8));

        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("a duplicate is not an error")
    void duplicateIsNotAnError() throws IOException {
        when(repository.saveIfAbsent(any())).thenReturn(PersistenceOutcome.DUPLICATE_IGNORED);
        consumer.onAnalysisEvent(fixture("ai-analysis-event.json"));
        verify(repository).saveIfAbsent(any());
    }

    @Test
    @DisplayName("S5: a payload without analyzedAt is rejected as invalid; the time is not completed and nothing is written")
    void missingAnalyzedAtIsRejected() throws IOException {
        byte[] payload = new String(fixture("ai-analysis-event.json"), StandardCharsets.UTF_8)
                .replace("\"analyzedAt\":1785406530.123456789,", "").getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> consumer.onAnalysisEvent(payload)).isInstanceOf(InvalidAnalysisEventException.class);
        verify(repository, never()).saveIfAbsent(any());
    }

    @Test
    @DisplayName("persistence failures propagate unchanged: nothing is caught or hidden")
    void failuresPropagate() throws IOException {
        RuntimeException[] failures = {
                new TransientPersistenceException("t"),
                new PermanentPersistenceException("p"),
                new DocumentIdCollisionException("id", List.of("verdict")),
                new PersistenceAccessDeniedException("a", new RuntimeException()),
                new IllegalStateException("unexpected")};
        for (RuntimeException failure : failures) {
            AiAnalysisRepositoryPort failing = mock(AiAnalysisRepositoryPort.class);
            when(failing.saveIfAbsent(any())).thenThrow(failure);
            AiAnalysisStorageConsumer failingConsumer = new AiAnalysisStorageConsumer(failing);

            assertThatThrownBy(() -> failingConsumer.onAnalysisEvent(fixture("ai-analysis-event.json")))
                    .as(failure.getClass().getSimpleName()).isSameAs(failure);
        }
    }
}
