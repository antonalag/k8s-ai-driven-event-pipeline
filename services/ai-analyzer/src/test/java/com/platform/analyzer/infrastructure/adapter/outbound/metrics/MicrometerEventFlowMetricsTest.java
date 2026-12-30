package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.DiscardReason;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.enums.ProcessedOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** pipeline-observability 20.2.1: {@link MicrometerEventFlowMetrics} on a {@code SimpleMeterRegistry}. */
class MicrometerEventFlowMetricsTest {

    private SimpleMeterRegistry registry;
    private MicrometerEventFlowMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerEventFlowMetrics(registry);
    }

    private double count(String name, String key, String value) {
        Counter counter = registry.find(name).tag(key, value).counter();
        assertThat(counter).as(name + "{" + key + "=" + value + "}").isNotNull();
        return counter.count();
    }

    private static void assertOnlyTagKey(Collection<? extends Meter> meters, String key) {
        meters.forEach(m -> assertThat(m.getId().getTags()).extracting(Tag::getKey).containsExactly(key));
    }

    @Test
    void preRegistersEveryAllowedCombinationAtZeroWithOnlyItsLabel() {
        assertThat(registry.find(MicrometerEventFlowMetrics.RECEIVED).counters())
                .extracting(c -> c.getId().getTag("status"))
                .containsExactlyInAnyOrder("Failed", "Pending", "Unknown", "Running", "Succeeded");
        assertThat(registry.find(MicrometerEventFlowMetrics.PROCESSED).counters())
                .extracting(c -> c.getId().getTag("outcome"))
                .containsExactlyInAnyOrder("analyzed", "degraded", "resolved");
        assertThat(registry.find(MicrometerEventFlowMetrics.DISCARDED).counters())
                .extracting(c -> c.getId().getTag("reason"))
                .containsExactlyInAnyOrder("not_actionable", "cooldown", "analysis_failed");
        assertThat(registry.getMeters()).hasSize(11).allSatisfy(m -> {
            assertThat(m).isInstanceOf(Counter.class);
            assertThat(((Counter) m).count()).isZero();
            assertThat(m.getId().getBaseUnit()).isNull();
            assertThat(m.getId().getTag("application")).isNull();
        });
        assertOnlyTagKey(registry.find(MicrometerEventFlowMetrics.RECEIVED).meters(), "status");
        assertOnlyTagKey(registry.find(MicrometerEventFlowMetrics.PROCESSED).meters(), "outcome");
        assertOnlyTagKey(registry.find(MicrometerEventFlowMetrics.DISCARDED).meters(), "reason");
    }

    @Test
    void eachCallIncrementsOnlyItsOwnSeries() {
        metrics.received(PodPhase.Failed);
        metrics.received(PodPhase.Failed);
        metrics.processed(ProcessedOutcome.DEGRADED);
        metrics.discarded(DiscardReason.ANALYSIS_FAILED);

        assertThat(count(MicrometerEventFlowMetrics.RECEIVED, "status", "Failed")).isEqualTo(2);
        assertThat(count(MicrometerEventFlowMetrics.RECEIVED, "status", "Pending")).isZero();
        assertThat(count(MicrometerEventFlowMetrics.PROCESSED, "outcome", "degraded")).isEqualTo(1);
        assertThat(count(MicrometerEventFlowMetrics.PROCESSED, "outcome", "analyzed")).isZero();
        assertThat(count(MicrometerEventFlowMetrics.DISCARDED, "reason", "analysis_failed")).isEqualTo(1);
        assertThat(count(MicrometerEventFlowMetrics.DISCARDED, "reason", "cooldown")).isZero();
    }

    @Test
    void nullStatusIsRecordedAsUnknown() {
        metrics.received(null);

        assertThat(count(MicrometerEventFlowMetrics.RECEIVED, "status", "Unknown")).isEqualTo(1);
    }

    @Test
    void nullOutcomeAndReasonRecordNothingAndNeverThrow() {
        assertThatCode(() -> {
            metrics.processed(null);
            metrics.discarded(null);
        }).doesNotThrowAnyException();

        assertThat(registry.getMeters()).hasSize(11)
                .allSatisfy(m -> assertThat(((Counter) m).count()).isZero());
    }
}
