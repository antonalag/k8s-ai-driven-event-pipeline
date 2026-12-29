package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.FailureClass;
import com.platform.analyzer.domain.port.outbound.RemediationVerdictMetricsPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Counts failures to persist the locally generated {@code HEALTHY} verdict
 * ({@code pipeline.remediation.verdict.persistence.failures}, label {@code failure_class} in
 * {@code transient|permanent|collision}, tag {@code application=ai-analyzer}). The counter is registered with the
 * registry, but this class exposes no endpoint: it is not operationally observable until the metrics phase
 * provides an export; the structured log of the orchestrator is the operational signal until then.
 */
@Component
public class MicrometerRemediationVerdictMetrics implements RemediationVerdictMetricsPort {

    static final String NAME = "pipeline.remediation.verdict.persistence.failures";

    private final Map<FailureClass, Counter> counters = new EnumMap<>(FailureClass.class);

    public MicrometerRemediationVerdictMetrics(MeterRegistry registry) {
        for (FailureClass failureClass : FailureClass.values()) {
            counters.put(failureClass, Counter.builder(NAME)
                    .description("Failures to persist the HEALTHY verdict generated after a successful remediation")
                    .tag("application", "ai-analyzer")
                    .tag("failure_class", failureClass.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
    }

    @Override
    public void recordHealthyVerdictPersistenceFailure(FailureClass failureClass) {
        counters.get(failureClass).increment();
    }
}
