package com.platform.analyzer.domain.model.valueobject;

import com.platform.analyzer.domain.exception.InvalidAnalysisEventException;

import java.time.Instant;

/**
 * Identifier of an analysis document: {@code {podName}-{analyzedAt epoch milliseconds}}.
 * A pure function of the record being persisted; it never reads a clock, and an absent
 * {@code analyzedAt} is rejected rather than replaced. The format is the one already used by existing
 * documents and by the UI, so nothing is renamed or migrated.
 */
public record AnalysisId(String value) {

    public AnalysisId {
        if (value == null || value.isBlank()) {
            throw new InvalidAnalysisEventException("analysis id must not be blank");
        }
    }

    /**
     * @throws InvalidAnalysisEventException if {@code podName} is null or blank or {@code analyzedAt} is null
     */
    public static AnalysisId of(String podName, Instant analyzedAt) {
        if (podName == null || podName.isBlank()) {
            throw new InvalidAnalysisEventException("podName must not be blank");
        }
        if (analyzedAt == null) {
            throw new InvalidAnalysisEventException("analyzedAt must not be null");
        }
        return new AnalysisId(podName + "-" + analyzedAt.toEpochMilli());
    }

    @Override
    public String toString() {
        return value;
    }
}
