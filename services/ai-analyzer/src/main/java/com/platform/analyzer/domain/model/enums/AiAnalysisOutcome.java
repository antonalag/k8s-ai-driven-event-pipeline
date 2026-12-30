package com.platform.analyzer.domain.model.enums;

/**
 * Outcome of one AI analysis attempt in the resilience decorator ({@code pipeline.ai.analysis.duration}, label {@code outcome}). Distinct from {@link AnalysisOrigin}.
 * Closed set of the contract {@code docs/contracts/pipeline-metrics.v1.yaml}; the label value is the lower-case name.
 */
public enum AiAnalysisOutcome {
    SUCCESS,
    ERROR,
    FALLBACK
}
