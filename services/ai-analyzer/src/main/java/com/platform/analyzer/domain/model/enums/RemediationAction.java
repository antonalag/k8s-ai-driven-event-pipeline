package com.platform.analyzer.domain.model.enums;

/**
 * Remediation action label ({@code pipeline.remediations}, label {@code action}); {@link #UNSUPPORTED} for any action outside the three tools.
 * Closed set of the contract {@code docs/contracts/pipeline-metrics.v1.yaml}; the label value is the lower-case name.
 */
public enum RemediationAction {
    RESTART_DEPLOYMENT,
    SCALE_DEPLOYMENT,
    FIX_CONTAINER_IMAGE,
    UNSUPPORTED
}
