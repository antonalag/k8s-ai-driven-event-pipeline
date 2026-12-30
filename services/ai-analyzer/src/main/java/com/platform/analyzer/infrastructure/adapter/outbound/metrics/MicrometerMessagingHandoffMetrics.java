package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import com.platform.analyzer.domain.model.enums.HandoffEventKind;
import com.platform.analyzer.domain.port.outbound.MessagingHandoffMetricsPort;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Micrometer counter {@code pipeline.messaging.handoff.failures}: both event kinds registered at construction.
 * Counts synchronous failures only: an asynchronous Kafka send failure is only logged by the producer callback and is neither propagated nor counted. The common tag {@code application} comes from the registry configuration
 * and is not set here.
 */
@Component
public class MicrometerMessagingHandoffMetrics implements MessagingHandoffMetricsPort {

    static final String NAME = "pipeline.messaging.handoff.failures";

    private final Map<HandoffEventKind, Counter> counters = new EnumMap<>(HandoffEventKind.class);

    public MicrometerMessagingHandoffMetrics(MeterRegistry registry) {
        for (HandoffEventKind kind : HandoffEventKind.values()) {
            counters.put(kind, Counter.builder(NAME)
                    .description("Synchronous failures of a messaging-port call (asynchronous broker failures are not detected)")
                    .tag("event_kind", kind.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
    }

    @Override
    public void failure(HandoffEventKind kind) {
        if (kind != null) {
            counters.get(kind).increment();
        }
    }
}
