package com.platform.analyzer.domain.exception;

/**
 * A persistence failure that may succeed if the operation is repeated later
 * (I/O errors, timeouts, throttling, 5xx, index blocks, version conflicts that persist).
 * Whether and how often to repeat is decided by the message-consumption mechanism, not here.
 */
public class TransientPersistenceException extends RuntimeException {

    public TransientPersistenceException(String message) {
        super(message);
    }

    public TransientPersistenceException(String message, Throwable cause) {
        super(message, cause);
    }
}
