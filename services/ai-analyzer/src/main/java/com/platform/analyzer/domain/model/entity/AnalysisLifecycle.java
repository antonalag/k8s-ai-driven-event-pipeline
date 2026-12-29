package com.platform.analyzer.domain.model.entity;

import com.platform.analyzer.domain.exception.InvalidLifecycleEventException;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;

import java.time.LocalDateTime;

/**
 * Mutable domain entity wrapping the immutable {@link AiAnalysis} record
 * with lifecycle state tracking.
 */
public class AnalysisLifecycle {

    private final String id;
    private final AiAnalysis analysis;
    private AnalysisStatus status;
    private LocalDateTime resolvedAt;
    private String resolutionReason;

    public AnalysisLifecycle(String id, AiAnalysis analysis) {
        this.id = id;
        this.analysis = analysis;
        this.status = AnalysisStatus.PENDING;
        this.resolvedAt = null;
        this.resolutionReason = null;
    }

    public AnalysisLifecycle(String id, AiAnalysis analysis,
                             AnalysisStatus status,
                             LocalDateTime resolvedAt,
                             String resolutionReason) {
        this.id = id;
        this.analysis = analysis;
        this.status = status;
        this.resolvedAt = resolvedAt;
        this.resolutionReason = resolutionReason;
    }

    /**
     * Transitions to DISMISSED state. Only allowed from PENDING.
     */
    public void dismiss(String reason, LocalDateTime timestamp) {
        if (this.status != AnalysisStatus.PENDING) {
            throw new IllegalStateException(
                "Cannot dismiss analysis in state: " + this.status);
        }
        this.status = AnalysisStatus.DISMISSED;
        this.resolvedAt = timestamp;
        this.resolutionReason = (reason == null || reason.isBlank())
            ? "Dismissed by operator"
            : reason;
    }

    /**
     * Applies a transition to a terminal status, as requested by a lifecycle event. The only way into a terminal
     * status is from PENDING; a terminal status is never left or replaced.
     *
     * @return {@code APPLIED} when the status changed; {@code ALREADY_APPLIED} when the entity already has
     *         {@code target}; {@code REJECTED_TERMINAL} when it has the other terminal status. In the last two
     *         cases the entity is left untouched.
     * @throws InvalidLifecycleEventException if {@code target} is null or not terminal
     */
    public LifecycleUpdateOutcome transitionTo(AnalysisStatus target, LocalDateTime timestamp, String reason) {
        if (target == null || !target.isTerminal()) {
            throw new InvalidLifecycleEventException("Target status must be terminal: " + target);
        }
        if (this.status == target) {
            return LifecycleUpdateOutcome.ALREADY_APPLIED;
        }
        if (isResolved()) {
            return LifecycleUpdateOutcome.REJECTED_TERMINAL;
        }
        this.status = target;
        this.resolvedAt = timestamp;
        this.resolutionReason = reason;
        return LifecycleUpdateOutcome.APPLIED;
    }

    public boolean isResolved() {
        return this.status == AnalysisStatus.DISMISSED
            || this.status == AnalysisStatus.REMEDIATED;
    }

    public String getId() { return id; }
    public AiAnalysis getAnalysis() { return analysis; }
    public AnalysisStatus getStatus() { return status; }
    public LocalDateTime getResolvedAt() { return resolvedAt; }
    public String getResolutionReason() { return resolutionReason; }
}
