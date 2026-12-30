package com.platform.analyzer.domain.model.enums;

/**
 * Outcome of a remediation request, assigned by origin ({@code pipeline.remediations}, label {@code outcome}).
 * Closed set of the contract {@code docs/contracts/pipeline-metrics.v1.yaml}; the label value is the lower-case name.
 */
public enum RemediationOutcome {
    SUCCESS,
    FAILURE,
    CIRCUIT_OPEN,
    REJECTED
}
