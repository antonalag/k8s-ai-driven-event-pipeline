package com.platform.analyzer.domain.port.outbound;

import com.platform.analyzer.domain.model.enums.DiscardReason;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.enums.ProcessedOutcome;

/**
 * Counts the event flow of {@code PodEventConsumer} ({@code pipeline.events.received}, {@code .processed},
 * {@code .discarded}). Counts are per delivery, including redeliveries. Implementations never throw and never
 * alter the caller's flow. The domain does not know how the counts are exposed.
 */
public interface EventFlowMetricsPort {

    /** One delivery received; a {@code null} status is recorded as {@link PodPhase#Unknown}. */
    void received(PodPhase status);

    /** One verdict handed off (not a broker acknowledgement); a {@code null} outcome records nothing. */
    void processed(ProcessedOutcome outcome);

    /** One delivery ended without a verdict hand-off; a {@code null} reason records nothing. */
    void discarded(DiscardReason reason);
}
