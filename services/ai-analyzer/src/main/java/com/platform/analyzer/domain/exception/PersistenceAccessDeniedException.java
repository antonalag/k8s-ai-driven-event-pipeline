package com.platform.analyzer.domain.exception;

/**
 * The store rejected the operation for authentication or authorization reasons
 * (a configuration problem, not a property of the message).
 */
public class PersistenceAccessDeniedException extends PermanentPersistenceException {

    public PersistenceAccessDeniedException(String message, Throwable cause) {
        super(message, cause);
    }
}
