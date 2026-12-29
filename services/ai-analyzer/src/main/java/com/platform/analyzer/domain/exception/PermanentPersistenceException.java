package com.platform.analyzer.domain.exception;

/**
 * A persistence failure that cannot succeed by repeating the same operation
 * (invalid input, identifier collision, rejected mapping, missing authorization).
 */
public class PermanentPersistenceException extends RuntimeException {

    public PermanentPersistenceException(String message) {
        super(message);
    }

    public PermanentPersistenceException(String message, Throwable cause) {
        super(message, cause);
    }
}
