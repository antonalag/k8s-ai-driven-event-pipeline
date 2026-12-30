package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.DismissalOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** pipeline-observability 20.2.1: {@link MicrometerDismissalMetrics} on a {@code SimpleMeterRegistry}. */
class MicrometerDismissalMetricsTest {

    private SimpleMeterRegistry registry;
    private MicrometerDismissalMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerDismissalMetrics(registry);
    }

    private double count(String outcome) {
        Counter counter = registry.find(MicrometerDismissalMetrics.NAME).tag("outcome", outcome).counter();
        assertThat(counter).as(outcome).isNotNull();
        return counter.count();
    }

    @Test
    void preRegistersTheFourOutcomesAtZero() {
        assertThat(registry.getMeters()).hasSize(4);
        assertThat(registry.find(MicrometerDismissalMetrics.NAME).counters())
                .extracting(c -> c.getId().getTag("outcome"))
                .containsExactlyInAnyOrder("dismissed", "not_found", "already_resolved", "error");
        registry.find(MicrometerDismissalMetrics.NAME).counters().forEach(c -> {
            assertThat(c.count()).isZero();
            assertThat(c.getId().getBaseUnit()).isNull();
            assertThat(c.getId().getTags()).extracting(Tag::getKey).containsExactly("outcome");
        });
    }

    @Test
    void eachCallIncrementsOnlyItsOwnOutcome() {
        metrics.record(DismissalOutcome.ALREADY_RESOLVED);

        assertThat(count("already_resolved")).isEqualTo(1);
        assertThat(count("dismissed")).isZero();
    }

    @Test
    void nullOutcomeRecordsNothingAndNeverThrows() {
        assertThatCode(() -> metrics.record(null)).doesNotThrowAnyException();

        assertThat(registry.getMeters()).hasSize(4)
                .allSatisfy(m -> assertThat(((Counter) m).count()).isZero());
    }
}
