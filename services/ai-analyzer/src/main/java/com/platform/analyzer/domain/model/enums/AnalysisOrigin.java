package com.platform.analyzer.domain.model.enums;

/**
 * Structural origin of an {@code AiAnalysis}, set by the application and never by the AI provider output.
 *
 * <p>{@link #FALLBACK} is set only by the AI resilience decorator when it builds a degraded result;
 * every other result, including AI model results and application-built HEALTHY results, is {@link #REGULAR}.
 * The origin is an in-process signal: it is not serialized and is not part of any event, document or REST contract.
 */
public enum AnalysisOrigin {
    REGULAR,
    FALLBACK
}
