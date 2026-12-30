package com.platform.analyzer.domain.model.valueobject;

import com.platform.analyzer.domain.model.enums.AnalysisOrigin;

import java.util.List;

/**
 * Structured output contract for the AI Analyzer.
 * Extended in Phase 15 with additive MCP intelligence fields.
 * Extended with modelUsed tracking for audit log history.
 * Extended with the structural {@link AnalysisOrigin} (pipeline-observability, R4): an in-process signal set by
 * the application, never by the AI provider output, and never serialized.
 */
public record AiAnalysis(
        String podName,
        String namespace,
        String verdict,
        String rootCauseAnalysis,
        List<String> recommendedActions,
        List<String> mcpToolsUsed,
        boolean mcpContextAvailable,
        String modelUsed,
        AnalysisOrigin origin
) {
    /**
     * Compact-canonical constructor — validates and defaults nullable fields.
     * A {@code null} origin is normalized to {@link AnalysisOrigin#REGULAR}: a missing value never yields a
     * degraded result.
     */
    public AiAnalysis {
        if (modelUsed == null || modelUsed.isBlank()) modelUsed = "unknown";
        if (mcpToolsUsed == null) mcpToolsUsed = List.of();
        if (origin == null) origin = AnalysisOrigin.REGULAR;
    }

    /**
     * Backward-compatible 8-arg constructor — preserves existing call sites. Origin is {@link AnalysisOrigin#REGULAR}.
     */
    public AiAnalysis(String podName, String namespace, String verdict,
                      String rootCauseAnalysis, List<String> recommendedActions,
                      List<String> mcpToolsUsed, boolean mcpContextAvailable, String modelUsed) {
        this(podName, namespace, verdict, rootCauseAnalysis,
             recommendedActions, mcpToolsUsed, mcpContextAvailable, modelUsed, AnalysisOrigin.REGULAR);
    }

    /**
     * Backward-compatible 7-arg constructor — preserves existing call sites.
     * Defaults modelUsed to "unknown".
     */
    public AiAnalysis(String podName, String namespace, String verdict,
                      String rootCauseAnalysis, List<String> recommendedActions,
                      List<String> mcpToolsUsed, boolean mcpContextAvailable) {
        this(podName, namespace, verdict, rootCauseAnalysis,
             recommendedActions, mcpToolsUsed, mcpContextAvailable, "unknown");
    }

    /**
     * Backward-compatible 5-arg constructor — preserves legacy call sites.
     * Defaults mcpToolsUsed to empty list, mcpContextAvailable to false, modelUsed to "unknown".
     */
    public AiAnalysis(String podName, String namespace, String verdict,
                      String rootCauseAnalysis, List<String> recommendedActions) {
        this(podName, namespace, verdict, rootCauseAnalysis,
             recommendedActions, List.of(), false, "unknown");
    }
}
