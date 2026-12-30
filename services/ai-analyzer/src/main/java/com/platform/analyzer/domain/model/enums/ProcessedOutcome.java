package com.platform.analyzer.domain.model.enums;

/**
 * Outcome of a delivery whose verdict was handed off ({@code pipeline.events.processed}, label {@code outcome}).
 * Closed set of the contract {@code docs/contracts/pipeline-metrics.v1.yaml}; the label value is the lower-case name.
 */
public enum ProcessedOutcome {
    ANALYZED,
    DEGRADED,
    RESOLVED
}
