package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.RemediationAction;
import com.platform.analyzer.domain.model.enums.RemediationOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** pipeline-observability 20.2.1: {@link MicrometerRemediationMetrics} on a {@code SimpleMeterRegistry}. */
class MicrometerRemediationMetricsTest {

    private static final List<String> ACTIONS =
            List.of("restart_deployment", "scale_deployment", "fix_container_image", "unsupported");
    private static final List<String> OUTCOMES = List.of("success", "failure", "circuit_open", "rejected");

    private SimpleMeterRegistry registry;
    private MicrometerRemediationMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerRemediationMetrics(registry);
    }

    private double count(String action, String outcome) {
        Counter counter = registry.find(MicrometerRemediationMetrics.NAME)
                .tag("action", action).tag("outcome", outcome).counter();
        assertThat(counter).as(action + "/" + outcome).isNotNull();
        return counter.count();
    }

    @Test
    void preRegistersAllSixteenCombinationsAtZero() {
        assertThat(registry.getMeters()).hasSize(16);
        Set<String> combinations = new HashSet<>();
        registry.find(MicrometerRemediationMetrics.NAME).counters().forEach(c -> {
            assertThat(c.count()).isZero();
            assertThat(c.getId().getBaseUnit()).isNull();
            assertThat(c.getId().getTags()).extracting(Tag::getKey).containsExactlyInAnyOrder("action", "outcome");
            combinations.add(c.getId().getTag("action") + "/" + c.getId().getTag("outcome"));
        });
        Set<String> expected = new HashSet<>();
        ACTIONS.forEach(a -> OUTCOMES.forEach(o -> expected.add(a + "/" + o)));
        assertThat(combinations).isEqualTo(expected);
    }

    @Test
    void eachCallIncrementsOnlyItsOwnCombination() {
        metrics.record(RemediationAction.SCALE_DEPLOYMENT, RemediationOutcome.REJECTED);
        metrics.record(RemediationAction.SCALE_DEPLOYMENT, RemediationOutcome.REJECTED);
        metrics.record(RemediationAction.RESTART_DEPLOYMENT, RemediationOutcome.CIRCUIT_OPEN);

        assertThat(count("scale_deployment", "rejected")).isEqualTo(2);
        assertThat(count("restart_deployment", "circuit_open")).isEqualTo(1);
        assertThat(count("scale_deployment", "failure")).isZero();
        assertThat(count("unsupported", "rejected")).isZero();
    }

    @Test
    void nullActionIsRecordedAsUnsupported() {
        metrics.record(null, RemediationOutcome.REJECTED);

        assertThat(count("unsupported", "rejected")).isEqualTo(1);
    }

    @Test
    void nullOutcomeRecordsNothingAndNeverThrows() {
        assertThatCode(() -> {
            metrics.record(RemediationAction.RESTART_DEPLOYMENT, null);
            metrics.record(null, null);
        }).doesNotThrowAnyException();

        assertThat(registry.getMeters()).hasSize(16)
                .allSatisfy(m -> assertThat(((Counter) m).count()).isZero());
    }
}
