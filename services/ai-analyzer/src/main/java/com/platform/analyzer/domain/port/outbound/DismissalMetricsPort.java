package com.platform.analyzer.domain.port.outbound;

import com.platform.analyzer.domain.model.enums.DismissalOutcome;

/**
 * Counts dismiss requests ({@code pipeline.dismissals}). Implementations never throw and never alter the caller's
 * flow.
 */
public interface DismissalMetricsPort {

    /** Records one request; a {@code null} outcome records nothing. */
    void record(DismissalOutcome outcome);
}
