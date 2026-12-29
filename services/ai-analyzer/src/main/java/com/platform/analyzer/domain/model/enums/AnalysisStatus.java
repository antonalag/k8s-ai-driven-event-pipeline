package com.platform.analyzer.domain.model.enums;

public enum AnalysisStatus {
    PENDING,
    REMEDIATED,
    DISMISSED;

    /** DISMISSED and REMEDIATED are terminal: no transition leaves them. */
    public boolean isTerminal() {
        return this == REMEDIATED || this == DISMISSED;
    }
}
