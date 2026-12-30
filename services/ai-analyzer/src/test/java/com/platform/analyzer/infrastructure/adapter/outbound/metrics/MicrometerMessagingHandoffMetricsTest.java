package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.HandoffEventKind;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** pipeline-observability 20.2.1: {@link MicrometerMessagingHandoffMetrics} on a {@code SimpleMeterRegistry}. */
class MicrometerMessagingHandoffMetricsTest {

    private SimpleMeterRegistry registry;
    private MicrometerMessagingHandoffMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerMessagingHandoffMetrics(registry);
    }

    private double count(String kind) {
        Counter counter = registry.find(MicrometerMessagingHandoffMetrics.NAME).tag("event_kind", kind).counter();
        assertThat(counter).as(kind).isNotNull();
        return counter.count();
    }

    @Test
    void preRegistersBothKindsAtZero() {
        assertThat(registry.getMeters()).hasSize(2);
        assertThat(registry.find(MicrometerMessagingHandoffMetrics.NAME).counters())
                .extracting(c -> c.getId().getTag("event_kind"))
                .containsExactlyInAnyOrder("analysis_verdict", "lifecycle_change");
        registry.find(MicrometerMessagingHandoffMetrics.NAME).counters().forEach(c -> {
            assertThat(c.count()).isZero();
            assertThat(c.getId().getBaseUnit()).isNull();
            assertThat(c.getId().getTags()).extracting(Tag::getKey).containsExactly("event_kind");
        });
    }

    @Test
    void eachCallIncrementsOnlyItsOwnKind() {
        metrics.failure(HandoffEventKind.LIFECYCLE_CHANGE);

        assertThat(count("lifecycle_change")).isEqualTo(1);
        assertThat(count("analysis_verdict")).isZero();
    }

    @Test
    void nullKindRecordsNothingAndNeverThrows() {
        assertThatCode(() -> metrics.failure(null)).doesNotThrowAnyException();

        assertThat(registry.getMeters()).hasSize(2)
                .allSatisfy(m -> assertThat(((Counter) m).count()).isZero());
    }
}
