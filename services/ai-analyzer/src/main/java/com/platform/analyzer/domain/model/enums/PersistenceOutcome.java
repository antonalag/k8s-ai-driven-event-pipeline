package com.platform.analyzer.domain.model.enums;

/** Expected business results of a create-only write. Failures are exceptions, not outcomes. */
public enum PersistenceOutcome {
    /** No document existed under the identifier; it was created. */
    CREATED,
    /** A document with equal relevant fields already existed (redelivery); nothing was written. */
    DUPLICATE_IGNORED
}
