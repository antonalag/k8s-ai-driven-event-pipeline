package com.platform.analyzer.domain.port.outbound;

import com.platform.analyzer.domain.model.enums.FailureClass;

/**
 * Counts persistence failures of the locally generated {@code HEALTHY} verdict written after a successful
 * remediation. The domain does not know how the count is exposed.
 */
public interface RemediationVerdictMetricsPort {

    void recordHealthyVerdictPersistenceFailure(FailureClass failureClass);
}
