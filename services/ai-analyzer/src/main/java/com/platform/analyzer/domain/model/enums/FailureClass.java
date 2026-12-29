package com.platform.analyzer.domain.model.enums;

/** Closed set of failure classes reported by the local (remediation) write route. */
public enum FailureClass {
    TRANSIENT,
    PERMANENT,
    COLLISION
}
