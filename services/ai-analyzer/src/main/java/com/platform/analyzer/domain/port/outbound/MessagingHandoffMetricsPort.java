package com.platform.analyzer.domain.port.outbound;

import com.platform.analyzer.domain.model.enums.HandoffEventKind;

/**
 * Counts synchronous failures of messaging-port calls ({@code pipeline.messaging.handoff.failures}) only:
 * an asynchronous Kafka send failure is only logged by the producer callback and is neither propagated nor counted. Implementations never throw and never alter the caller's flow.
 */
public interface MessagingHandoffMetricsPort {

    /** Records one failed hand-off attempt; a {@code null} kind records nothing. */
    void failure(HandoffEventKind kind);
}
