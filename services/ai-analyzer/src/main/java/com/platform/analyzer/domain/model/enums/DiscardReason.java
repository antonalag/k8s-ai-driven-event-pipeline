package com.platform.analyzer.domain.model.enums;

/**
 * Reason a delivery ends without a verdict hand-off ({@code pipeline.events.discarded}, label {@code reason}).
 * Closed set of the contract {@code docs/contracts/pipeline-metrics.v1.yaml}; the label value is the lower-case name.
 */
public enum DiscardReason {
    NOT_ACTIONABLE,
    COOLDOWN,
    ANALYSIS_FAILED
}
