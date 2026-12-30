package com.platform.analyzer.domain.service;

import ch.qos.logback.classic.Level;
import com.platform.analyzer.domain.exception.DocumentIdCollisionException;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.PersistenceAccessDeniedException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.domain.model.valueobject.RemediationResult;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import com.platform.analyzer.domain.port.outbound.RemediationPort;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationVerdictMetrics;
import com.platform.analyzer.infrastructure.integration.LogCapture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Tasks 3.6/3.7 (route L; scenarios S14, S23, S24, S25, S26): the HEALTHY verdict written after a successful
 * remediation is create-only, its identity instant comes from the injected clock, a failure never changes the
 * remediation result and is never silent (structured ERROR log and counter), and there is NO recovery of any kind.
 */
@DisplayName("RemediationOrchestrator persistence (route L)")
class RemediationOrchestratorPersistenceTest {

    private static final Instant NOW = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final String SECRET = "secret-exception-detail";

    private RemediationPort remediationPort;
    private AiAnalysisRepositoryPort repository;
    private SimpleMeterRegistry registry;
    private RemediationOrchestrator orchestrator;
    private final UUID correlationId = UUID.fromString("11111111-2222-3333-4444-555555555555");

    @BeforeEach
    void setUp() {
        remediationPort = mock(RemediationPort.class);
        repository = mock(AiAnalysisRepositoryPort.class);
        registry = new SimpleMeterRegistry();
        orchestrator = new RemediationOrchestrator(remediationPort, repository,
                Clock.fixed(NOW, ZoneOffset.UTC), new MicrometerRemediationVerdictMetrics(registry),
                new MicrometerRemediationMetrics(new SimpleMeterRegistry()));
        when(remediationPort.restartDeployment(any())).thenReturn(
                new RemediationResult.Success("restart_deployment", Instant.parse("2026-01-01T00:00:00Z"), Map.of()));
    }

    private RemediationResult run() {
        return orchestrator.execute("restart_deployment", correlationId, "payment", "prod", null, null, null);
    }

    private double count(String failureClass) {
        return registry.find("pipeline.remediation.verdict.persistence.failures")
                .tag("failure_class", failureClass).counter().count();
    }

    private void assertNoFailureCounted() {
        assertThat(count("transient") + count("permanent") + count("collision")).isZero();
    }

    @Test
    @DisplayName("S25: persists create-only through saveIfAbsent with the clock instant, no source timestamp, deterministic id")
    void usesTheInjectedClock() {
        when(repository.saveIfAbsent(any())).thenReturn(PersistenceOutcome.CREATED);

        assertThat(run()).isInstanceOf(RemediationResult.Success.class);
        run();

        ArgumentCaptor<PersistableAnalysis> captor = ArgumentCaptor.forClass(PersistableAnalysis.class);
        verify(repository, times(2)).saveIfAbsent(captor.capture());
        PersistableAnalysis first = captor.getAllValues().get(0);
        assertThat(first.analyzedAt()).isEqualTo(NOW);
        assertThat(first.sourceEventTimestamp()).isNull();
        assertThat(first.analysis().verdict()).isEqualTo("HEALTHY");
        assertThat(first.analysis().podName()).isEqualTo("payment-remediated-resolved");
        assertThat(first.id().value()).isEqualTo("payment-remediated-resolved-1785406530123");
        assertThat(captor.getAllValues().get(1).id()).isEqualTo(first.id());
        verifyNoMoreInteractions(repository);
        assertNoFailureCounted();
    }

    @Test
    @DisplayName("S26: a duplicate is not a failure: INFO, no ERROR, counters untouched")
    void duplicateIsNotAFailure() {
        when(repository.saveIfAbsent(any())).thenReturn(PersistenceOutcome.DUPLICATE_IGNORED);
        try (LogCapture logs = new LogCapture(RemediationOrchestrator.class)) {
            assertThat(run()).isInstanceOf(RemediationResult.Success.class);
            assertThat(logs.events(Level.ERROR)).isEmpty();
            assertThat(logs.messages(Level.INFO)).anyMatch(m -> m.contains("DUPLICATE_IGNORED"));
        }
        assertNoFailureCounted();
    }

    @Test
    @DisplayName("S23/S24: transient, permanent, access-denied, collision and unexpected failures: result unchanged, one structured ERROR each, matching counter, one call and nothing else")
    void failuresAreVisibleAndNeverRecovered() {
        record Case(RuntimeException failure, String expectedClass) { }
        Case[] cases = {
                new Case(new TransientPersistenceException(SECRET), "transient"),
                new Case(new PermanentPersistenceException(SECRET), "permanent"),
                new Case(new PersistenceAccessDeniedException(SECRET, new RuntimeException()), "permanent"),
                new Case(new DocumentIdCollisionException("payment-remediated-resolved-1785406530123", java.util.List.of("verdict")), "collision"),
                new Case(new IllegalStateException(SECRET), "transient")};
        for (Case c : cases) {
            setUp();
            when(repository.saveIfAbsent(any())).thenThrow(c.failure());
            try (LogCapture logs = new LogCapture(RemediationOrchestrator.class)) {
                RemediationResult result = run();

                assertThat(result).as("remediation result is unchanged").isInstanceOf(RemediationResult.Success.class);
                java.util.List<String> errors = logs.messages(Level.ERROR);
                assertThat(errors).as(c.failure().getClass().getSimpleName()).hasSize(1);
                String event = errors.get(0);
                assertThat(event).contains("\"event\":\"healthy_verdict_persistence_failed\"",
                        "\"correlationId\":\"" + correlationId + "\"",
                        "\"action\":\"restart_deployment\"",
                        "\"deployment\":\"payment\"",
                        "\"namespace\":\"prod\"",
                        "\"analysisId\":\"payment-remediated-resolved-1785406530123\"",
                        "\"failureClass\":\"" + c.expectedClass() + "\"",
                        "\"autoRecovery\":\"none\"",
                        "\"exception\":\"" + c.failure().getClass().getSimpleName() + "\"");
                assertThat(event).doesNotContain(SECRET);
            }
            assertThat(count(c.expectedClass())).isEqualTo(1);
            for (String other : new String[]{"transient", "permanent", "collision"}) {
                if (!other.equals(c.expectedClass())) {
                    assertThat(count(other)).isZero();
                }
            }
            verify(repository, times(1)).saveIfAbsent(any());          // no retry, no second write
            verifyNoMoreInteractions(repository);                       // no other recovery path
        }
    }

    @Test
    @DisplayName("a failed remediation persists nothing")
    void failedRemediationPersistsNothing() {
        when(remediationPort.restartDeployment(any())).thenReturn(
                new RemediationResult.Failure("restart_deployment", "E", "failed", Instant.parse("2026-01-01T00:00:00Z")));
        run();
        verify(repository, never()).saveIfAbsent(any());
    }
}
