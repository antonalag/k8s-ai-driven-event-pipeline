package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.FailureClass;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Task 3.7 (V10): registration and increments on a registry. The counter is not exported anywhere (KL-2). */
@DisplayName("MicrometerRemediationVerdictMetrics (task 3.7)")
class MicrometerRemediationVerdictMetricsTest {

    private static final String NAME = "pipeline.remediation.verdict.persistence.failures";

    private static double count(SimpleMeterRegistry registry, String failureClass) {
        Counter counter = registry.find(NAME).tag("failure_class", failureClass).counter();
        assertThat(counter).as(failureClass).isNotNull();
        return counter.count();
    }

    @Test
    @DisplayName("registers exactly the three closed series at zero, with failure_class and application only")
    void registersTheClosedSet() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new MicrometerRemediationVerdictMetrics(registry);

        assertThat(registry.find(NAME).counters()).hasSize(3);
        for (String failureClass : new String[]{"transient", "permanent", "collision"}) {
            assertThat(count(registry, failureClass)).isZero();
        }
        registry.find(NAME).counters().forEach(c -> {
            assertThat(c.getId().getTags()).extracting(t -> t.getKey()).containsExactlyInAnyOrder("application", "failure_class");
            assertThat(c.getId().getTag("application")).isEqualTo("ai-analyzer");
        });
    }

    @Test
    @DisplayName("each failure class increments only its own counter")
    void incrementsOnlyTheMatchingSeries() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerRemediationVerdictMetrics metrics = new MicrometerRemediationVerdictMetrics(registry);

        metrics.recordHealthyVerdictPersistenceFailure(FailureClass.TRANSIENT);
        metrics.recordHealthyVerdictPersistenceFailure(FailureClass.TRANSIENT);
        metrics.recordHealthyVerdictPersistenceFailure(FailureClass.COLLISION);

        assertThat(count(registry, "transient")).isEqualTo(2);
        assertThat(count(registry, "collision")).isEqualTo(1);
        assertThat(count(registry, "permanent")).isZero();
    }
}
