package com.platform.analyzer.domain.exception;

import java.time.Instant;

/**
 * A lifecycle event refers to a document that does not exist (yet). Transient: on a consumer-group replay
 * the lifecycle event can be processed before the document is created. Carries what is needed to replay it.
 */
public class LifecycleTargetNotFoundException extends TransientPersistenceException {

    private final String analysisId;
    private final String newStatus;
    private final Instant resolvedAt;

    public LifecycleTargetNotFoundException(String analysisId, String newStatus, Instant resolvedAt) {
        super("Lifecycle target not found: analysisId=" + analysisId
                + " newStatus=" + newStatus + " resolvedAt=" + resolvedAt);
        this.analysisId = analysisId;
        this.newStatus = newStatus;
        this.resolvedAt = resolvedAt;
    }

    public String getAnalysisId() {
        return analysisId;
    }

    public String getNewStatus() {
        return newStatus;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }
}
