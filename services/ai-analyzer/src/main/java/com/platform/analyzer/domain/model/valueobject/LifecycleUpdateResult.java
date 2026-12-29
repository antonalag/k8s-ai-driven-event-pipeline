package com.platform.analyzer.domain.model.valueobject;

import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;

/**
 * Result of a lifecycle status update: the outcome and the status stored after the call
 * ({@code null} only when the target document does not exist).
 */
public record LifecycleUpdateResult(LifecycleUpdateOutcome outcome, AnalysisStatus currentStatus) {

    public LifecycleUpdateResult {
        if (outcome == null) {
            throw new IllegalArgumentException("outcome must not be null");
        }
        if (outcome == LifecycleUpdateOutcome.TARGET_NOT_FOUND) {
            if (currentStatus != null) {
                throw new IllegalArgumentException("currentStatus must be null when the target is not found");
            }
        } else if (currentStatus == null) {
            throw new IllegalArgumentException("currentStatus is required for outcome " + outcome);
        }
    }

    public static LifecycleUpdateResult targetNotFound() {
        return new LifecycleUpdateResult(LifecycleUpdateOutcome.TARGET_NOT_FOUND, null);
    }
}
