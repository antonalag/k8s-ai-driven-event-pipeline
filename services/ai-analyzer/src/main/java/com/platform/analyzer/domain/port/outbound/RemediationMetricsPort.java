package com.platform.analyzer.domain.port.outbound;

import com.platform.analyzer.domain.model.enums.RemediationAction;
import com.platform.analyzer.domain.model.enums.RemediationOutcome;

/**
 * Counts remediation requests handled by the orchestrator ({@code pipeline.remediations}). Implementations never
 * throw and never alter the caller's flow.
 */
public interface RemediationMetricsPort {

    /**
     * Records one request. A {@code null} action is recorded as {@link RemediationAction#UNSUPPORTED}; a
     * {@code null} outcome records nothing.
     */
    void record(RemediationAction action, RemediationOutcome outcome);
}
