package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.AiAnalysisOutcome;
import com.platform.analyzer.domain.model.enums.AiProvider;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** pipeline-observability 20.2.1: {@link MicrometerAiAnalysisMetrics} on a {@code SimpleMeterRegistry}. */
class MicrometerAiAnalysisMetricsTest {

    private SimpleMeterRegistry registry;
    private MicrometerAiAnalysisMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerAiAnalysisMetrics(registry);
    }

    private Timer timer(String provider, String outcome) {
        Timer timer = registry.find(MicrometerAiAnalysisMetrics.NAME)
                .tag("provider", provider).tag("outcome", outcome).timer();
        assertThat(timer).as(provider + "/" + outcome).isNotNull();
        return timer;
    }

    private long totalCount() {
        return registry.find(MicrometerAiAnalysisMetrics.NAME).timers().stream().mapToLong(Timer::count).sum();
    }

    @Test
    void preRegistersAllSixCombinationsIncludingByokAtZero() {
        assertThat(registry.find(MicrometerAiAnalysisMetrics.NAME).timers()).hasSize(6);
        // SimpleMeterRegistry also publishes each SLO bucket as an auxiliary gauge "<name>.histogram" tagged "le"
        // (5 per timer). The Prometheus registry does not: see OwnMetricsPrometheusScrapeTest (9 samples per timer).
        assertThat(registry.find(MicrometerAiAnalysisMetrics.NAME + ".histogram").gauges()).hasSize(30)
                .allSatisfy(g -> assertThat(g.getId().getTag("le")).isNotNull());
        assertThat(registry.getMeters()).hasSize(36);
        Set<String> combinations = new HashSet<>();
        registry.find(MicrometerAiAnalysisMetrics.NAME).timers().forEach(t -> {
            assertThat(t.count()).isZero();
            assertThat(t.getId().getTags()).extracting(Tag::getKey).containsExactlyInAnyOrder("provider", "outcome");
            assertThat(t.getId().getTag("application")).isNull();
            combinations.add(t.getId().getTag("provider") + "/" + t.getId().getTag("outcome"));
        });
        assertThat(combinations).containsExactlyInAnyOrder(
                "ollama/success", "ollama/error", "ollama/fallback",
                "byok/success", "byok/error", "byok/fallback");
    }

    @Test
    void bucketsAreExactlyTheFiveServiceLevelObjectivesAndThereAreNoPercentiles() {
        HistogramSnapshot snapshot = timer("ollama", "success").takeSnapshot();

        assertThat(Arrays.stream(snapshot.histogramCounts()).map(b -> b.bucket(TimeUnit.SECONDS)).toList())
                .containsExactly(1.0, 5.0, 10.0, 30.0, 60.0);
        assertThat(snapshot.percentileValues()).isEmpty();
    }

    @Test
    void recordsADurationOnlyInItsOwnCombinationAndBucket() {
        metrics.record(AiProvider.BYOK, AiAnalysisOutcome.ERROR, Duration.ofSeconds(7));

        Timer timer = timer("byok", "error");
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.SECONDS)).isEqualTo(7.0);
        List<Double> cumulative = Arrays.stream(timer.takeSnapshot().histogramCounts())
                .map(CountAtBucket::count).toList();
        assertThat(cumulative).containsExactly(0.0, 0.0, 1.0, 1.0, 1.0);
        assertThat(totalCount()).isEqualTo(1);
    }

    @Test
    void aDurationAboveSixtySecondsIsCountedButFallsOutsideEveryFiniteBucket() {
        metrics.record(AiProvider.OLLAMA, AiAnalysisOutcome.SUCCESS, Duration.ofSeconds(90));

        Timer timer = timer("ollama", "success");
        assertThat(timer.count()).isEqualTo(1);
        assertThat(Arrays.stream(timer.takeSnapshot().histogramCounts()).map(CountAtBucket::count).toList())
                .containsOnly(0.0);
    }

    @Test
    void invalidInputsRecordNothingAndNeverThrow() {
        assertThatCode(() -> {
            metrics.record(null, AiAnalysisOutcome.SUCCESS, Duration.ofSeconds(1));
            metrics.record(AiProvider.OLLAMA, null, Duration.ofSeconds(1));
            metrics.record(AiProvider.OLLAMA, AiAnalysisOutcome.SUCCESS, null);
            metrics.record(AiProvider.OLLAMA, AiAnalysisOutcome.SUCCESS, Duration.ZERO);
            metrics.record(AiProvider.OLLAMA, AiAnalysisOutcome.SUCCESS, Duration.ofMillis(-5));
            metrics.record(null, null, null);
        }).doesNotThrowAnyException();

        assertThat(totalCount()).isZero();
        assertThat(registry.getMeters()).hasSize(36);
        assertThat(registry.find(MicrometerAiAnalysisMetrics.NAME).timers()).hasSize(6);
    }
}
