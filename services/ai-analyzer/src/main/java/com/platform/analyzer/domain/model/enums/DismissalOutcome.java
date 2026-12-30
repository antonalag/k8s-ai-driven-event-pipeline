package com.platform.analyzer.domain.model.enums;

/**
 * Outcome of a dismiss request ({@code pipeline.dismissals}, label {@code outcome}).
 * Closed set of the contract {@code docs/contracts/pipeline-metrics.v1.yaml}; the label value is the lower-case name.
 */
public enum DismissalOutcome {
    DISMISSED,
    NOT_FOUND,
    ALREADY_RESOLVED,
    ERROR
}
