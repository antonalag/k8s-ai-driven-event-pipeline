package com.platform.analyzer.domain.exception;

/**
 * A lifecycle event that cannot be applied: blank {@code analysisId}, absent {@code resolvedAt}
 * or a target status that is not a terminal status.
 */
public class InvalidLifecycleEventException extends PermanentPersistenceException {

    public InvalidLifecycleEventException(String message) {
        super(message);
    }
}
