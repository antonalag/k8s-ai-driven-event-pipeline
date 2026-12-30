package com.platform.analyzer.domain.model.enums;

/**
 * AI provider of an analysis attempt ({@code pipeline.ai.analysis.duration}, label {@code provider}).
 * Closed set of the contract {@code docs/contracts/pipeline-metrics.v1.yaml}; the label value is the lower-case name.
 */
public enum AiProvider {
    OLLAMA,
    BYOK
}
