package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.AiAnalysisOutcome;
import com.platform.analyzer.domain.model.enums.AiProvider;
import com.platform.analyzer.domain.port.outbound.AiAnalysisMetricsPort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Micrometer timer {@code pipeline.ai.analysis.duration} with service-level-objective buckets 1, 5, 10, 30 and 60 s
 * and no percentile histogram or percentiles. All six provider/outcome combinations are registered at construction,
 * including the provider that is not active. The common tag {@code application} comes from the registry
 * configuration and is not set here.
 */
@Component
public class MicrometerAiAnalysisMetrics implements AiAnalysisMetricsPort {

    static final String NAME = "pipeline.ai.analysis.duration";
    static final Duration[] BUCKETS = {
            Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(10),
            Duration.ofSeconds(30), Duration.ofSeconds(60)};

    private final Map<AiProvider, Map<AiAnalysisOutcome, Timer>> timers = new EnumMap<>(AiProvider.class);

    public MicrometerAiAnalysisMetrics(MeterRegistry registry) {
        for (AiProvider provider : AiProvider.values()) {
            Map<AiAnalysisOutcome, Timer> byOutcome = new EnumMap<>(AiAnalysisOutcome.class);
            for (AiAnalysisOutcome outcome : AiAnalysisOutcome.values()) {
                byOutcome.put(outcome, Timer.builder(NAME)
                        .description("Wall-clock latency of one AI analysis attempt in the AI resilience decorator")
                        .tag("provider", provider.name().toLowerCase(Locale.ROOT))
                        .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                        .serviceLevelObjectives(BUCKETS)
                        .publishPercentileHistogram(false)
                        .register(registry));
            }
            timers.put(provider, byOutcome);
        }
    }

    @Override
    public void record(AiProvider provider, AiAnalysisOutcome outcome, Duration duration) {
        if (provider == null || outcome == null || duration == null || duration.isZero() || duration.isNegative()) {
            return;
        }
        timers.get(provider).get(outcome).record(duration);
    }
}
