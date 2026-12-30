package com.platform.analyzer.domain.model.enums;

/**
 * Kind of messaging hand-off whose synchronous call failed ({@code pipeline.messaging.handoff.failures}, label {@code event_kind}).
 * Closed set of the contract {@code docs/contracts/pipeline-metrics.v1.yaml}; the label value is the lower-case name.
 */
public enum HandoffEventKind {
    ANALYSIS_VERDICT,
    LIFECYCLE_CHANGE
}
