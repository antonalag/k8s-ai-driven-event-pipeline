package com.platform.analyzer.infrastructure.adapter.outbound.resilience;

import com.platform.analyzer.domain.exception.AiAnalysisException;
import com.platform.analyzer.domain.model.enums.AiAnalysisOutcome;
import com.platform.analyzer.domain.model.enums.AiProvider;
import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.domain.port.outbound.AiAnalysisMetricsPort;
import com.platform.analyzer.domain.port.outbound.AiLanguageModelPort;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerAiAnalysisMetrics;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * pipeline-observability 20.2.3: {@code pipeline.ai.analysis.duration} recorded by
 * {@link ResilientAiLanguageModelAdapter}, with the real 20.2.1 adapter on a {@code SimpleMeterRegistry}.
 */
class ResilientAiLanguageModelAdapterMetricsTest {

    private static final String NAME = "pipeline.ai.analysis.duration";
    private static final KubernetesEvent EVENT =
            new KubernetesEvent("api-7d9f8b-xkp2q", "prod", PodPhase.Failed, Instant.parse("2026-01-01T00:00:00Z"));
    private static final AiAnalysis DELEGATE_RESULT = new AiAnalysis("api-7d9f8b-xkp2q", "prod", "CRITICAL_FAILURE",
            "OOMKilled", List.of("Increase memory"), List.of(), false, "llama3.1");

    private SimpleMeterRegistry registry;
    private MicrometerAiAnalysisMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new MicrometerAiAnalysisMetrics(registry);
    }

    private ResilientAiLanguageModelAdapter adapter(AiLanguageModelPort delegate, CircuitBreaker breaker,
                                                    AiProvider provider) {
        return new ResilientAiLanguageModelAdapter(delegate, breaker, metrics, provider);
    }

    private static CircuitBreaker closed() {
        return CircuitBreaker.ofDefaults("t");
    }

    private static CircuitBreaker open() {
        CircuitBreaker breaker = CircuitBreaker.ofDefaults("t");
        breaker.transitionToOpenState();
        return breaker;
    }

    private Timer timer(AiProvider provider, AiAnalysisOutcome outcome) {
        Timer timer = registry.find(NAME)
                .tag("provider", provider.name().toLowerCase(Locale.ROOT))
                .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                .timer();
        assertThat(timer).as(provider + "/" + outcome).isNotNull();
        return timer;
    }

    /** The given combination has {@code expected} samples and every other combination has none. */
    private void assertOnly(AiProvider provider, AiAnalysisOutcome outcome, long expected) {
        assertThat(registry.find(NAME).timers()).hasSize(6);
        for (AiProvider p : AiProvider.values()) {
            for (AiAnalysisOutcome o : AiAnalysisOutcome.values()) {
                long count = timer(p, o).count();
                assertThat(count).as(p + "/" + o).isEqualTo(p == provider && o == outcome ? expected : 0);
            }
        }
    }

    private void assertNoSamples() {
        assertThat(registry.find(NAME).timers()).hasSize(6).allSatisfy(t -> assertThat(t.count()).isZero());
    }

    private static void assertDegraded(AiAnalysis result) {
        assertThat(result.verdict()).isEqualTo("DEGRADED");
        assertThat(result.origin()).isEqualTo(AnalysisOrigin.FALLBACK);
        assertThat(result.rootCauseAnalysis()).isEqualTo("AI provider unavailable (circuit breaker open)");
    }

    @Test
    void successRecordsOneOllamaSuccessSampleAndReturnsTheSameResult() {
        AiAnalysis result = adapter((e, h, c) -> DELEGATE_RESULT, closed(), AiProvider.OLLAMA).analyze(EVENT, List.of());

        assertThat(result).isSameAs(DELEGATE_RESULT);
        assertOnly(AiProvider.OLLAMA, AiAnalysisOutcome.SUCCESS, 1);
    }

    @Test
    void aDelegateReturningNullIsStillASuccessAndNullIsReturned() {
        AiAnalysis result = adapter((e, h, c) -> null, closed(), AiProvider.OLLAMA).analyze(EVENT, List.of());

        assertThat(result).isNull();
        assertOnly(AiProvider.OLLAMA, AiAnalysisOutcome.SUCCESS, 1);
    }

    @Test
    void aiAnalysisExceptionRecordsErrorAndReturnsTheDegradedFallbackResult() {
        AiAnalysis result = adapter((e, h, c) -> {
            throw new AiAnalysisException("provider failure");
        }, closed(), AiProvider.OLLAMA).analyze(EVENT, List.of());

        assertDegraded(result);
        assertOnly(AiProvider.OLLAMA, AiAnalysisOutcome.ERROR, 1);
    }

    @Test
    void resourceAccessExceptionRecordsErrorAndReturnsTheDegradedFallbackResult() {
        AiAnalysis result = adapter((e, h, c) -> {
            throw new ResourceAccessException("network failure");
        }, closed(), AiProvider.OLLAMA).analyze(EVENT, List.of());

        assertDegraded(result);
        assertOnly(AiProvider.OLLAMA, AiAnalysisOutcome.ERROR, 1);
    }

    @Test
    void callNotPermittedRecordsFallbackAndReturnsTheDegradedFallbackResult() {
        List<Integer> delegateCalls = new ArrayList<>();
        AiAnalysis result = adapter((e, h, c) -> {
            delegateCalls.add(1);
            return DELEGATE_RESULT;
        }, open(), AiProvider.OLLAMA).analyze(EVENT, List.of());

        assertDegraded(result);
        assertThat(delegateCalls).isEmpty();
        assertOnly(AiProvider.OLLAMA, AiAnalysisOutcome.FALLBACK, 1);
    }

    @Test
    void anUncaughtExceptionRecordsNoSampleAndPropagatesTheSameInstance() {
        IllegalStateException failure = new IllegalStateException("not caught by the decorator");

        assertThatThrownBy(() -> adapter((e, h, c) -> {
            throw failure;
        }, closed(), AiProvider.OLLAMA).analyze(EVENT, List.of())).isSameAs(failure);

        assertNoSamples();
    }

    @Test
    void nCallsRecordNSamplesOnePerAttempt() {
        ResilientAiLanguageModelAdapter adapter = adapter((e, h, c) -> DELEGATE_RESULT, closed(), AiProvider.OLLAMA);

        for (int i = 0; i < 5; i++) {
            adapter.analyze(EVENT, List.of());
        }

        assertOnly(AiProvider.OLLAMA, AiAnalysisOutcome.SUCCESS, 5);
    }

    @Test
    void byokProviderIsLabelledByok() {
        adapter((e, h, c) -> DELEGATE_RESULT, closed(), AiProvider.BYOK).analyze(EVENT, List.of());

        assertOnly(AiProvider.BYOK, AiAnalysisOutcome.SUCCESS, 1);
    }

    @Test
    void nullProviderRecordsNothingAndKeepsTheDecoratorBehavior() {
        ResilientAiLanguageModelAdapter adapter = adapter((e, h, c) -> DELEGATE_RESULT, closed(), null);
        ResilientAiLanguageModelAdapter failing = adapter((e, h, c) -> {
            throw new AiAnalysisException("provider failure");
        }, closed(), null);

        assertThat(adapter.analyze(EVENT, List.of())).isSameAs(DELEGATE_RESULT);
        assertDegraded(failing.analyze(EVENT, List.of()));
        assertNoSamples();
    }

    @Test
    void aSlowDelegateRecordsAtLeastItsDuration() {
        List<Duration> recorded = new ArrayList<>();
        AiAnalysisMetricsPort capturing = (provider, outcome, duration) -> {
            recorded.add(duration);
            metrics.record(provider, outcome, duration);
        };
        ResilientAiLanguageModelAdapter adapter = new ResilientAiLanguageModelAdapter((e, h, c) -> {
            sleep(50);
            return DELEGATE_RESULT;
        }, closed(), capturing, AiProvider.OLLAMA);

        long before = System.nanoTime();
        adapter.analyze(EVENT, List.of());
        long wall = System.nanoTime() - before;

        assertThat(recorded).hasSize(1);
        assertThat(recorded.get(0)).isPositive().isGreaterThanOrEqualTo(Duration.ofMillis(50))
                .isLessThanOrEqualTo(Duration.ofNanos(wall));
        assertThat(timer(AiProvider.OLLAMA, AiAnalysisOutcome.SUCCESS).totalTime(TimeUnit.MILLISECONDS))
                .isGreaterThanOrEqualTo(50.0);
    }

    @Test
    void theTimerUsedHasExactlyTheFiveServiceLevelObjectiveBuckets() {
        adapter((e, h, c) -> DELEGATE_RESULT, closed(), AiProvider.OLLAMA).analyze(EVENT, List.of());

        Timer timer = timer(AiProvider.OLLAMA, AiAnalysisOutcome.SUCCESS);
        CountAtBucket[] buckets = timer.takeSnapshot().histogramCounts();
        assertThat(Arrays.stream(buckets).map(b -> b.bucket(TimeUnit.SECONDS)).toList())
                .containsExactly(1.0, 5.0, 10.0, 30.0, 60.0);
        assertThat(timer.takeSnapshot().percentileValues()).isEmpty();
        // a sub-second success lands in every bucket (cumulative)
        assertThat(Arrays.stream(buckets).map(CountAtBucket::count).toList())
                .containsExactly(1.0, 1.0, 1.0, 1.0, 1.0);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
