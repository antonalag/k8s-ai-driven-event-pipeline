package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.DiscardReason;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.enums.ProcessedOutcome;
import com.platform.analyzer.domain.port.outbound.EventFlowMetricsPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Micrometer counters of the event flow ({@code pipeline.events.received|processed|discarded}). Every allowed label
 * combination is registered at construction with value zero; no meter is ever created afterwards. The common tag
 * {@code application} comes from the registry configuration and is not set here.
 */
@Component
public class MicrometerEventFlowMetrics implements EventFlowMetricsPort {

    static final String RECEIVED = "pipeline.events.received";
    static final String PROCESSED = "pipeline.events.processed";
    static final String DISCARDED = "pipeline.events.discarded";

    private final Map<PodPhase, Counter> received = new EnumMap<>(PodPhase.class);
    private final Map<ProcessedOutcome, Counter> processed = new EnumMap<>(ProcessedOutcome.class);
    private final Map<DiscardReason, Counter> discarded = new EnumMap<>(DiscardReason.class);

    public MicrometerEventFlowMetrics(MeterRegistry registry) {
        for (PodPhase status : PodPhase.values()) {
            received.put(status, Counter.builder(RECEIVED)
                    .description("Deliveries of k8s-pod-events records to PodEventConsumer, including redeliveries")
                    .tag("status", status.name())
                    .register(registry));
        }
        for (ProcessedOutcome outcome : ProcessedOutcome.values()) {
            processed.put(outcome, Counter.builder(PROCESSED)
                    .description("Verdicts handed off synchronously by PodEventConsumer (not broker acknowledgement)")
                    .tag("outcome", outcome.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
        for (DiscardReason reason : DiscardReason.values()) {
            discarded.put(reason, Counter.builder(DISCARDED)
                    .description("Deliveries that end without a verdict hand-off")
                    .tag("reason", reason.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
    }

    @Override
    public void received(PodPhase status) {
        received.get(status == null ? PodPhase.Unknown : status).increment();
    }

    @Override
    public void processed(ProcessedOutcome outcome) {
        if (outcome != null) {
            processed.get(outcome).increment();
        }
    }

    @Override
    public void discarded(DiscardReason reason) {
        if (reason != null) {
            discarded.get(reason).increment();
        }
    }
}
