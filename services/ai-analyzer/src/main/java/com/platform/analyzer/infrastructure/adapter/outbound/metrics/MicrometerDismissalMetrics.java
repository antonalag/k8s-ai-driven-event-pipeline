package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.DismissalOutcome;
import com.platform.analyzer.domain.port.outbound.DismissalMetricsPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Micrometer counter {@code pipeline.dismissals}: all four outcomes registered at construction. The common tag
 * {@code application} comes from the registry configuration and is not set here.
 */
@Component
public class MicrometerDismissalMetrics implements DismissalMetricsPort {

    static final String NAME = "pipeline.dismissals";

    private final Map<DismissalOutcome, Counter> counters = new EnumMap<>(DismissalOutcome.class);

    public MicrometerDismissalMetrics(MeterRegistry registry) {
        for (DismissalOutcome outcome : DismissalOutcome.values()) {
            counters.put(outcome, Counter.builder(NAME)
                    .description("Dismiss requests handled by DismissAnalysisService")
                    .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
    }

    @Override
    public void record(DismissalOutcome outcome) {
        if (outcome != null) {
            counters.get(outcome).increment();
        }
    }
}
