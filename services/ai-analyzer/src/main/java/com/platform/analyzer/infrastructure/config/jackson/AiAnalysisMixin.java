package com.platform.analyzer.infrastructure.config.jackson;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Jackson mixin that applies {@code @JsonIgnoreProperties(ignoreUnknown = true)}
 * to the domain value object {@code AiAnalysis} without polluting the domain layer
 * with framework annotations.
 *
 * <p>The structural {@code origin} is ignored in both directions (pipeline-observability, R4): an AI provider
 * response can never set it, an unexpected value in that response never causes a parse error, and it never
 * appears in serialized JSON.
 */
@JsonIgnoreProperties(value = "origin", ignoreUnknown = true)
public abstract class AiAnalysisMixin {
}
