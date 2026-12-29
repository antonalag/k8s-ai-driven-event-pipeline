package com.platform.analyzer.domain.exception;

/**
 * An analysis record that cannot be given an identity: {@code analyzedAt} is absent
 * (it is never replaced by the current time) or {@code podName} is blank, or the record is missing.
 */
public class InvalidAnalysisEventException extends PermanentPersistenceException {

    public InvalidAnalysisEventException(String message) {
        super(message);
    }
}
