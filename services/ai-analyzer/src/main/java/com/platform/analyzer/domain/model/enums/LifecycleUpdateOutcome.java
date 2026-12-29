package com.platform.analyzer.domain.model.enums;

/** Expected business results of a lifecycle status update. */
public enum LifecycleUpdateOutcome {
    /** The status was changed. */
    APPLIED,
    /** The document already had the requested terminal status; nothing was written. */
    ALREADY_APPLIED,
    /** The document has a different terminal status; it was preserved and nothing was written. */
    REJECTED_TERMINAL,
    /** No document exists under the identifier; nothing was created. */
    TARGET_NOT_FOUND
}
