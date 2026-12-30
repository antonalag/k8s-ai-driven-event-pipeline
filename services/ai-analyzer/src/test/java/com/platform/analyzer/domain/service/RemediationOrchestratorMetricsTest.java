package com.platform.analyzer.domain.service;

import com.platform.analyzer.domain.exception.RemediationException;
import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.valueobject.RemediationResult;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import com.platform.analyzer.domain.port.outbound.RemediationPort;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationVerdictMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * pipeline-observability 20.2.4: {@code pipeline.remediations} recorded by {@link RemediationOrchestrator}, with the
 * real 20.2.1 adapter and the existing {@link MicrometerRemediationVerdictMetrics} on one {@code SimpleMeterRegistry}.
 */
class RemediationOrchestratorMetricsTest {

    private static final String NAME = "pipeline.remediations";
    private static final String VERDICT = "pipeline.remediation.verdict.persistence.failures";
    private static final Instant APPLIED = Instant.parse("2026-01-01T00:00:00Z");
    private static final UUID CORRELATION = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final List<String> ACTIONS =
            List.of("restart_deployment", "scale_deployment", "fix_container_image", "unsupported");
    private static final List<String> OUTCOMES = List.of("success", "failure", "circuit_open", "rejected");

    private RemediationPort port;
    private AiAnalysisRepositoryPort repository;
    private SimpleMeterRegistry registry;
    private RemediationOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        port = mock(RemediationPort.class);
        repository = mock(AiAnalysisRepositoryPort.class);
        when(repository.saveIfAbsent(any())).thenReturn(PersistenceOutcome.CREATED);
        registry = new SimpleMeterRegistry();
        orchestrator = new RemediationOrchestrator(port, repository,
                Clock.fixed(Instant.parse("2026-07-30T10:15:30Z"), ZoneOffset.UTC),
                new MicrometerRemediationVerdictMetrics(registry), new MicrometerRemediationMetrics(registry));
    }

    private RemediationResult execute(String action, Integer replicas, String container, String image) {
        return orchestrator.execute(action, CORRELATION, "payment", "prod", replicas, container, image);
    }

    private RemediationResult restart() {
        return execute("restart_deployment", null, null, null);
    }

    private static RemediationResult.Failure failure(String action, String code) {
        return new RemediationResult.Failure(action, code, "detail of " + code, APPLIED);
    }

    private double count(String action, String outcome) {
        Counter counter = registry.find(NAME).tag("action", action).tag("outcome", outcome).counter();
        assertThat(counter).as(action + "/" + outcome).isNotNull();
        return counter.count();
    }

    /** Exactly one combination has {@code expected}; the other 15 stay at zero. */
    private void assertOnly(String action, String outcome, double expected) {
        assertThat(registry.find(NAME).counters()).hasSize(16);
        for (String a : ACTIONS) {
            for (String o : OUTCOMES) {
                assertThat(count(a, o)).as(a + "/" + o)
                        .isEqualTo(a.equals(action) && o.equals(outcome) ? expected : 0.0);
            }
        }
    }

    private void assertNoRemediationSample() {
        assertThat(registry.find(NAME).counters()).hasSize(16).allSatisfy(c -> assertThat(c.count()).isZero());
    }

    private double verdictFailures() {
        return registry.find(VERDICT).counters().stream().mapToDouble(Counter::count).sum();
    }

    @Test
    void restartSuccessIsCountedAndTheSameResultIsReturnedAndTheVerdictIsPersisted() {
        RemediationResult.Success success = new RemediationResult.Success("restart_deployment", APPLIED, Map.of());
        when(port.restartDeployment(any())).thenReturn(success);

        assertThat(restart()).isSameAs(success);

        assertOnly("restart_deployment", "success", 1);
        verify(repository, times(1)).saveIfAbsent(any());
        assertThat(verdictFailures()).isZero();
    }

    @Test
    void scaleSuccessIsCounted() {
        RemediationResult.Success success = new RemediationResult.Success("scale_deployment", APPLIED, Map.of());
        when(port.scaleDeployment(any())).thenReturn(success);

        assertThat(execute("scale_deployment", 3, null, null)).isSameAs(success);

        assertOnly("scale_deployment", "success", 1);
        verify(repository, times(1)).saveIfAbsent(any());
    }

    @Test
    void fixImageSuccessIsCounted() {
        RemediationResult.Success success = new RemediationResult.Success("fix_container_image", APPLIED, Map.of());
        when(port.fixContainerImage(any())).thenReturn(success);

        assertThat(execute("fix_container_image", null, "app", "nginx:1.27")).isSameAs(success);

        assertOnly("fix_container_image", "success", 1);
        verify(repository, times(1)).saveIfAbsent(any());
    }

    @Test
    void aFailingVerdictPersistenceAfterSuccessKeepsBothSignalsIndependent() {
        when(port.restartDeployment(any())).thenReturn(
                new RemediationResult.Success("restart_deployment", APPLIED, Map.of()));
        when(repository.saveIfAbsent(any())).thenThrow(new IllegalStateException("store down"));

        assertThat(restart()).isInstanceOf(RemediationResult.Success.class);

        assertOnly("restart_deployment", "success", 1);
        assertThat(registry.find(VERDICT).tag("failure_class", "transient").counter().count()).isEqualTo(1);
        assertThat(registry.find(VERDICT).counters()).hasSize(3);
    }

    @Test
    void scaleWithoutReplicasIsRejectedWithoutCallingThePort() {
        RemediationResult result = execute("scale_deployment", null, null, null);

        assertThat(((RemediationResult.Failure) result).errorCode()).isEqualTo("INVALID_PARAMS");
        assertOnly("scale_deployment", "rejected", 1);
        verifyNoInteractions(port);
        verify(repository, never()).saveIfAbsent(any());
    }

    @Test
    void fixWithoutContainerNameIsRejectedWithoutCallingThePort() {
        execute("fix_container_image", null, null, "nginx:1.27");

        assertOnly("fix_container_image", "rejected", 1);
        verifyNoInteractions(port);
    }

    @Test
    void fixWithoutCorrectImageIsRejectedWithoutCallingThePort() {
        execute("fix_container_image", null, "app", " ");

        assertOnly("fix_container_image", "rejected", 1);
        verifyNoInteractions(port);
    }

    @Test
    void anUnknownNonEmptyActionIsUnsupportedRejectedAndTheRawValueIsNeverALabel() {
        RemediationResult result = execute("delete_namespace", null, null, null);

        assertThat(((RemediationResult.Failure) result).errorCode()).isEqualTo("UNSUPPORTED_ACTION");
        assertOnly("unsupported", "rejected", 1);
        verifyNoInteractions(port);
        assertThat(registry.getMeters()).flatExtracting(m -> m.getId().getTags()).extracting(Tag::getValue)
                .doesNotContain("delete_namespace");
    }

    @Test
    void invalidParamsFromThePortIsAFailureNotARejection() {
        RemediationResult.Failure fromPort = failure("restart_deployment", "INVALID_PARAMS");
        when(port.restartDeployment(any())).thenReturn(fromPort);

        assertThat(restart()).isSameAs(fromPort);

        assertOnly("restart_deployment", "failure", 1);
    }

    @Test
    void circuitOpenFromThePortIsCircuitOpen() {
        RemediationResult.Failure fromPort = failure("restart_deployment", "CIRCUIT_OPEN");
        when(port.restartDeployment(any())).thenReturn(fromPort);

        assertThat(restart()).isSameAs(fromPort);

        assertOnly("restart_deployment", "circuit_open", 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESOURCE_NOT_FOUND", "TIMEOUT", "UPSTREAM_FAILURE", "FORBIDDEN", "MCP_ERROR_-32700"})
    void otherPortFailuresAreFailures(String code) {
        RemediationResult.Failure fromPort = failure("restart_deployment", code);
        when(port.restartDeployment(any())).thenReturn(fromPort);

        assertThat(restart()).isSameAs(fromPort);

        assertOnly("restart_deployment", "failure", 1);
        verify(repository, never()).saveIfAbsent(any());
    }

    @Test
    void remediationExceptionIsAFailureAndTheSameInstancePropagates() {
        RemediationException failure = new RemediationException("mcp unreachable");
        when(port.scaleDeployment(any())).thenThrow(failure);

        assertThatThrownBy(() -> execute("scale_deployment", 2, null, null)).isSameAs(failure);

        assertOnly("scale_deployment", "failure", 1);
        verify(repository, never()).saveIfAbsent(any());
    }

    @Test
    void anotherRuntimeExceptionFromThePortRecordsNoSampleAndPropagates() {
        IllegalStateException failure = new IllegalStateException("unexpected");
        when(port.restartDeployment(any())).thenThrow(failure);

        assertThatThrownBy(this::restart).isSameAs(failure);

        assertNoRemediationSample();
    }

    @Test
    void aCommandValidationExceptionIsNotCounted() {
        // replicas outside 0..10: ScaleCommand throws before the port is called (documented gap, unreachable via REST)
        assertThatThrownBy(() -> execute("scale_deployment", 11, null, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertNoRemediationSample();
        verifyNoInteractions(port);
    }

    @Test
    void aNullActionFailsWithTheSameNullPointerExceptionAndIsNotCounted() {
        assertThatThrownBy(() -> execute(null, null, null, null)).isInstanceOf(NullPointerException.class);

        assertNoRemediationSample();
        verifyNoInteractions(port);
    }

    @Test
    void anEmptyActionFailsWithTheSameIllegalArgumentExceptionAndIsNotCounted() {
        assertThatThrownBy(() -> execute("", null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("action must not be blank");

        assertNoRemediationSample();
        verifyNoInteractions(port);
    }

    @Test
    void theNewCounterDoesNotChangeTheExistingVerdictMetric() {
        when(port.restartDeployment(any())).thenReturn(
                new RemediationResult.Success("restart_deployment", APPLIED, Map.of()));
        restart();
        execute("scale_deployment", null, null, null);

        assertThat(registry.find(VERDICT).counters()).hasSize(3)
                .allSatisfy(c -> assertThat(c.count()).isZero());
        assertThat(registry.find(VERDICT).counters()).extracting(Meter::getId)
                .allSatisfy(id -> assertThat(id.getTag("application")).isEqualTo("ai-analyzer"));
    }
}
