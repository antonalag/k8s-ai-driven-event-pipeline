package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.RemediationAction;
import com.platform.analyzer.domain.model.enums.RemediationOutcome;
import com.platform.analyzer.domain.port.outbound.RemediationMetricsPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Micrometer counter {@code pipeline.remediations}: all 16 action/outcome combinations registered at construction.
 * The common tag {@code application} comes from the registry configuration and is not set here.
 */
@Component
public class MicrometerRemediationMetrics implements RemediationMetricsPort {

    static final String NAME = "pipeline.remediations";

    private final Map<RemediationAction, Map<RemediationOutcome, Counter>> counters =
            new EnumMap<>(RemediationAction.class);

    public MicrometerRemediationMetrics(MeterRegistry registry) {
        for (RemediationAction action : RemediationAction.values()) {
            Map<RemediationOutcome, Counter> byOutcome = new EnumMap<>(RemediationOutcome.class);
            for (RemediationOutcome outcome : RemediationOutcome.values()) {
                byOutcome.put(outcome, Counter.builder(NAME)
                        .description("Remediation requests handled by RemediationOrchestrator, outcome by origin")
                        .tag("action", action.name().toLowerCase(Locale.ROOT))
                        .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                        .register(registry));
            }
            counters.put(action, byOutcome);
        }
    }

    @Override
    public void record(RemediationAction action, RemediationOutcome outcome) {
        if (outcome == null) {
            return;
        }
        counters.get(action == null ? RemediationAction.UNSUPPORTED : action).get(outcome).increment();
    }
}
