package com.platform.analyzer.domain.port.outbound;

import com.platform.analyzer.domain.model.enums.HandoffEventKind;

/**
 * Counts synchronous failures of messaging-port calls ({@code pipeline.messaging.handoff.failures}). It does not
 * detect asynchronous broker failures (TD-1). Implementations never throw and never alter the caller's flow.
 */
public interface MessagingHandoffMetricsPort {

    /** Records one failed hand-off attempt; a {@code null} kind records nothing. */
    void failure(HandoffEventKind kind);
}
