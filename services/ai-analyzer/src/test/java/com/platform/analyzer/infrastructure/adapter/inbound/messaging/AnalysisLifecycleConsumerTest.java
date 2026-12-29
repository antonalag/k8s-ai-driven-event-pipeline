package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.platform.analyzer.domain.exception.InvalidLifecycleEventException;
import com.platform.analyzer.domain.exception.LifecycleTargetNotFoundException;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;
import com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent;
import com.platform.analyzer.domain.model.valueobject.LifecycleUpdateResult;
import com.platform.analyzer.domain.port.outbound.AnalysisLifecycleRepositoryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tasks 4.5 and 6.2: the lifecycle listener validates before any I/O, completes on business results, raises a
 * transient failure for a missing target and never swallows a failure.
 */
@ExtendWith(MockitoExtension.class)
class AnalysisLifecycleConsumerTest {

    private static final Instant NOW = Instant.parse("2026-07-30T10:20:00.250Z");

    @Mock
    private AnalysisLifecycleRepositoryPort repository;

    private AnalysisLifecycleConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new AnalysisLifecycleConsumer(repository);
    }

    private static AnalysisLifecycleEvent event(String id, String newStatus, Instant resolvedAt, String eventType) {
        return new AnalysisLifecycleEvent(id, "crash-pod", "production", "PENDING", newStatus, "False positive",
                resolvedAt, eventType);
    }

    @Test
    @DisplayName("LIFECYCLE_CHANGE calls updateStatus with the typed status and the exact instant")
    void lifecycleChangeEventCallsUpdateStatus() {
        when(repository.updateStatus(anyString(), any(), any(), any()))
                .thenReturn(new LifecycleUpdateResult(LifecycleUpdateOutcome.APPLIED, AnalysisStatus.DISMISSED));

        consumer.onLifecycleEvent(event("doc-123", "DISMISSED", NOW, "LIFECYCLE_CHANGE"));

        verify(repository).updateStatus("doc-123", AnalysisStatus.DISMISSED, NOW, "False positive");
    }

    @Test
    @DisplayName("S12: ALREADY_APPLIED and REJECTED_TERMINAL are business results: the listener completes normally")
    void businessResultsCompleteNormally() {
        when(repository.updateStatus(anyString(), any(), any(), any()))
                .thenReturn(new LifecycleUpdateResult(LifecycleUpdateOutcome.ALREADY_APPLIED, AnalysisStatus.DISMISSED))
                .thenReturn(new LifecycleUpdateResult(LifecycleUpdateOutcome.REJECTED_TERMINAL, AnalysisStatus.DISMISSED));

        assertThatCode(() -> consumer.onLifecycleEvent(event("doc-1", "DISMISSED", NOW, "LIFECYCLE_CHANGE"))).doesNotThrowAnyException();
        assertThatCode(() -> consumer.onLifecycleEvent(event("doc-1", "REMEDIATED", NOW, "LIFECYCLE_CHANGE"))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("S9: a missing target is a TRANSIENT failure carrying what is needed to replay the event")
    void missingTargetIsTransient() {
        when(repository.updateStatus(anyString(), any(), any(), any())).thenReturn(LifecycleUpdateResult.targetNotFound());

        assertThatThrownBy(() -> consumer.onLifecycleEvent(event("doc-missing", "DISMISSED", NOW, "LIFECYCLE_CHANGE")))
                .isInstanceOfSatisfying(LifecycleTargetNotFoundException.class, e -> {
                    assertThat(e.getAnalysisId()).isEqualTo("doc-missing");
                    assertThat(e.getNewStatus()).isEqualTo("DISMISSED");
                    assertThat(e.getResolvedAt()).isEqualTo(NOW);
                })
                .isInstanceOf(TransientPersistenceException.class);
    }

    @Test
    @DisplayName("events that are not LIFECYCLE_CHANGE (other type, null type) are skipped without calling the repository")
    void nonLifecycleEventsAreSkipped() {
        consumer.onLifecycleEvent(event("doc-456", "DISMISSED", NOW, "SOME_OTHER_TYPE"));
        consumer.onLifecycleEvent(event("doc-789", "DISMISSED", NOW, null));

        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("invalid events are permanent failures raised before any I/O: blank id, null resolvedAt, PENDING, unknown or null status")
    void invalidEventsFailBeforeAnyIo() {
        AnalysisLifecycleEvent[] invalid = {
                event(" ", "DISMISSED", NOW, "LIFECYCLE_CHANGE"),
                event(null, "DISMISSED", NOW, "LIFECYCLE_CHANGE"),
                event("doc-1", "DISMISSED", null, "LIFECYCLE_CHANGE"),
                event("doc-1", "PENDING", NOW, "LIFECYCLE_CHANGE"),
                event("doc-1", "UNKNOWN_STATUS", NOW, "LIFECYCLE_CHANGE"),
                event("doc-1", null, NOW, "LIFECYCLE_CHANGE")};
        for (AnalysisLifecycleEvent bad : invalid) {
            assertThatThrownBy(() -> consumer.onLifecycleEvent(bad))
                    .as(String.valueOf(bad))
                    .isInstanceOf(InvalidLifecycleEventException.class)
                    .isInstanceOf(PermanentPersistenceException.class);
        }
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("repository failures propagate unchanged: nothing is caught or hidden (replaces the test that asserted the swallow)")
    void repositoryFailuresPropagate() {
        RuntimeException[] failures = {
                new TransientPersistenceException("t"),
                new PermanentPersistenceException("p"),
                new IllegalStateException("unexpected")};
        for (RuntimeException failure : failures) {
            doThrow(failure).when(repository).updateStatus(anyString(), any(), any(), any());
            assertThatThrownBy(() -> consumer.onLifecycleEvent(event("doc-1", "DISMISSED", NOW, "LIFECYCLE_CHANGE")))
                    .as(failure.getClass().getSimpleName()).isSameAs(failure);
        }
    }
}
