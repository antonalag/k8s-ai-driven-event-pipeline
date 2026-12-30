package com.platform.analyzer.domain.service;

import com.platform.analyzer.domain.exception.AnalysisAlreadyResolvedException;
import com.platform.analyzer.domain.exception.AnalysisNotFoundException;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.model.entity.AnalysisLifecycle;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.DismissalResult;
import com.platform.analyzer.domain.port.outbound.AnalysisLifecycleRepositoryPort;
import com.platform.analyzer.domain.port.outbound.LifecycleMessagingPort;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerDismissalMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerMessagingHandoffMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationVerdictMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.common.KafkaException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * pipeline-observability 20.2.5: {@code pipeline.dismissals} and {@code pipeline.messaging.handoff.failures}
 * recorded by {@link DismissAnalysisService}, with the real 20.2.1 adapters on one {@code SimpleMeterRegistry} and the
 * repository and messaging ports mocked.
 */
class DismissAnalysisServiceMetricsTest {

    private static final String DISMISSALS = "pipeline.dismissals";
    private static final String HANDOFF = "pipeline.messaging.handoff.failures";
    private static final String ID = "payment-7d9f8b-xkp2q-1785406530123";
    private static final AiAnalysis ANALYSIS =
            new AiAnalysis("payment-7d9f8b-xkp2q", "prod", "CRITICAL_FAILURE", "OOMKilled", List.of("x"));

    private AnalysisLifecycleRepositoryPort repository;
    private LifecycleMessagingPort messaging;
    private SimpleMeterRegistry registry;
    private DismissAnalysisService service;

    @BeforeEach
    void setUp() {
        repository = mock(AnalysisLifecycleRepositoryPort.class);
        messaging = mock(LifecycleMessagingPort.class);
        registry = new SimpleMeterRegistry();
        // the remediation adapters share the registry only to prove that dismissals leave them untouched
        new MicrometerRemediationMetrics(registry);
        new MicrometerRemediationVerdictMetrics(registry);
        service = new DismissAnalysisService(repository, messaging,
                new MicrometerDismissalMetrics(registry), new MicrometerMessagingHandoffMetrics(registry));
    }

    private void pending() {
        when(repository.findById(ID)).thenReturn(Optional.of(new AnalysisLifecycle(ID, ANALYSIS)));
    }

    private double dismissal(String outcome) {
        Counter counter = registry.find(DISMISSALS).tag("outcome", outcome).counter();
        assertThat(counter).as(outcome).isNotNull();
        return counter.count();
    }

    private double handoff(String kind) {
        Counter counter = registry.find(HANDOFF).tag("event_kind", kind).counter();
        assertThat(counter).as(kind).isNotNull();
        return counter.count();
    }

    /** The four dismissal outcomes and the two hand-off kinds, with exactly the expected values. */
    private void assertCounts(Map<String, Double> dismissals, double lifecycleChange) {
        assertThat(registry.find(DISMISSALS).counters()).hasSize(4);
        assertThat(registry.find(HANDOFF).counters()).hasSize(2);
        for (String outcome : List.of("dismissed", "not_found", "already_resolved", "error")) {
            assertThat(dismissal(outcome)).as(outcome).isEqualTo(dismissals.getOrDefault(outcome, 0.0));
        }
        assertThat(handoff("lifecycle_change")).isEqualTo(lifecycleChange);
        assertThat(handoff("analysis_verdict")).isZero();
    }

    private void assertRemediationMetricsUntouched() {
        assertThat(registry.find("pipeline.remediations").counters()).hasSize(16)
                .allSatisfy(c -> assertThat(c.count()).isZero());
        assertThat(registry.find("pipeline.remediation.verdict.persistence.failures").counters()).hasSize(3)
                .allSatisfy(c -> assertThat(c.count()).isZero());
    }

    @Test
    void successIsDismissedWithoutHandoffAndResultAndEventAreUnchanged() {
        pending();

        DismissalResult result = service.dismiss(ID, "noise");

        assertThat(result.analysisId()).isEqualTo(ID);
        assertThat(result.newStatus()).isEqualTo(AnalysisStatus.DISMISSED);
        ArgumentCaptor<AnalysisLifecycleEvent> event = ArgumentCaptor.forClass(AnalysisLifecycleEvent.class);
        verify(messaging, times(1)).publishLifecycleEvent(event.capture());
        assertThat(event.getValue().analysisId()).isEqualTo(ID);
        assertThat(event.getValue().previousStatus()).isEqualTo("PENDING");
        assertThat(event.getValue().newStatus()).isEqualTo("DISMISSED");
        assertThat(event.getValue().resolutionReason()).isEqualTo("noise");
        assertThat(event.getValue().eventType()).isEqualTo("LIFECYCLE_CHANGE");
        verify(repository, times(1)).save(any());
        assertCounts(Map.of("dismissed", 1.0), 0);
        assertRemediationMetricsUntouched();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void nullOrBlankReasonKeepsTheDefaultReasonAndIsDismissed(String reason) {
        pending();

        service.dismiss(ID, reason);

        ArgumentCaptor<AnalysisLifecycleEvent> event = ArgumentCaptor.forClass(AnalysisLifecycleEvent.class);
        verify(messaging).publishLifecycleEvent(event.capture());
        assertThat(event.getValue().resolutionReason()).isEqualTo("Dismissed by operator");
        assertCounts(Map.of("dismissed", 1.0), 0);
    }

    @Test
    void anEmptyReadIsNotFoundWithTheSameExceptionAndNothingPublished() {
        when(repository.findById(ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.dismiss(ID, "x")).isInstanceOf(AnalysisNotFoundException.class);

        verify(repository, never()).save(any());
        verify(messaging, never()).publishLifecycleEvent(any());
        assertCounts(Map.of("not_found", 1.0), 0);
    }

    @Test
    void aTerminalReadIsAlreadyResolvedWithTheSameExceptionAndNothingPublished() {
        when(repository.findById(ID)).thenReturn(Optional.of(new AnalysisLifecycle(ID, ANALYSIS,
                AnalysisStatus.REMEDIATED, LocalDateTime.now(), "fixed")));

        assertThatThrownBy(() -> service.dismiss(ID, "x")).isInstanceOf(AnalysisAlreadyResolvedException.class);

        verify(repository, never()).save(any());
        verify(messaging, never()).publishLifecycleEvent(any());
        assertCounts(Map.of("already_resolved", 1.0), 0);
    }

    @Test
    void notFoundThrownBySaveIsClassifiedByTypeAndTheSameInstancePropagates() {
        pending();
        AnalysisNotFoundException failure = new AnalysisNotFoundException(ID);
        doThrow(failure).when(repository).save(any());

        assertThatThrownBy(() -> service.dismiss(ID, "x")).isSameAs(failure);

        verify(messaging, never()).publishLifecycleEvent(any());
        assertCounts(Map.of("not_found", 1.0), 0);
    }

    @Test
    void alreadyResolvedThrownBySaveIsClassifiedByTypeAndTheSameInstancePropagates() {
        pending();
        AnalysisAlreadyResolvedException failure = new AnalysisAlreadyResolvedException(ID, "REMEDIATED");
        doThrow(failure).when(repository).save(any());

        assertThatThrownBy(() -> service.dismiss(ID, "x")).isSameAs(failure);

        verify(messaging, never()).publishLifecycleEvent(any());
        assertCounts(Map.of("already_resolved", 1.0), 0);
    }

    @Test
    void illegalStateFromSaveIsAnErrorAndNothingPublished() {
        pending();
        IllegalStateException failure = new IllegalStateException("read without version");
        doThrow(failure).when(repository).save(any());

        assertThatThrownBy(() -> service.dismiss(ID, "x")).isSameAs(failure);

        verify(messaging, never()).publishLifecycleEvent(any());
        assertCounts(Map.of("error", 1.0), 0);
    }

    @Test
    void permanentPersistenceFromSaveIsAnErrorAndNothingPublished() {
        pending();
        PermanentPersistenceException failure = new PermanentPersistenceException("mapping");
        doThrow(failure).when(repository).save(any());

        assertThatThrownBy(() -> service.dismiss(ID, "x")).isSameAs(failure);

        verify(messaging, never()).publishLifecycleEvent(any());
        assertCounts(Map.of("error", 1.0), 0);
    }

    @Test
    void aRuntimeExceptionFromTheReadIsAnError() {
        RuntimeException failure = new RuntimeException("store down");
        when(repository.findById(ID)).thenThrow(failure);

        assertThatThrownBy(() -> service.dismiss(ID, "x")).isSameAs(failure);

        verify(repository, never()).save(any());
        verify(messaging, never()).publishLifecycleEvent(any());
        assertCounts(Map.of("error", 1.0), 0);
    }

    @Test
    void aRepositoryExceptionWithANullIdentifierIsAnErrorWithoutNewValidation() {
        IllegalArgumentException failure = new IllegalArgumentException("id must not be null");
        when(repository.findById(null)).thenThrow(failure);

        assertThatThrownBy(() -> service.dismiss(null, "x")).isSameAs(failure);

        assertCounts(Map.of("error", 1.0), 0);
    }

    @Test
    void aSynchronousPublicationFailureAfterSaveIsDismissedPlusLifecycleHandoffAndNotAnError() {
        pending();
        KafkaException failure = new KafkaException("max.block.ms expired");
        doThrow(failure).when(messaging).publishLifecycleEvent(any());

        assertThatThrownBy(() -> service.dismiss(ID, "x")).isSameAs(failure);

        verify(repository, times(1)).save(any());
        assertCounts(Map.of("dismissed", 1.0), 1);
        assertThat(dismissal("error")).isZero();
    }

    @Test
    void labelsAreOnlyTheClosedSetsAndCarryNoDynamicValue() {
        pending();
        service.dismiss(ID, "free text reason");
        when(repository.findById("other-id")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.dismiss("other-id", "x")).isInstanceOf(AnalysisNotFoundException.class);

        assertThat(registry.find(DISMISSALS).counters()).flatExtracting(c -> c.getId().getTags())
                .extracting(Tag::getKey).containsOnly("outcome");
        assertThat(registry.find(HANDOFF).counters()).flatExtracting(c -> c.getId().getTags())
                .extracting(Tag::getKey).containsOnly("event_kind");
        assertThat(registry.getMeters()).flatExtracting(m -> m.getId().getTags()).extracting(Tag::getValue)
                .doesNotContain(ID, "other-id", "free text reason", "payment-7d9f8b-xkp2q", "prod");
        assertCounts(Map.of("dismissed", 1.0, "not_found", 1.0), 0);
        assertRemediationMetricsUntouched();
    }
}
