package com.platform.analyzer.domain.model.valueobject;

import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T1 (pipeline-observability 20.2.0): every existing constructor and a {@code null} origin yield
 * {@link AnalysisOrigin#REGULAR}; {@link AnalysisOrigin#FALLBACK} appears only when passed explicitly.
 */
@Tag("Feature: pipeline-observability")
class AiAnalysisOriginTest {

    @Test
    void fiveArgumentConstructorYieldsRegular() {
        AiAnalysis analysis = new AiAnalysis("p", "ns", "DEGRADED", "cause", List.of());

        assertThat(analysis.origin()).isEqualTo(AnalysisOrigin.REGULAR);
    }

    @Test
    void sevenArgumentConstructorYieldsRegular() {
        AiAnalysis analysis = new AiAnalysis("p", "ns", "DEGRADED", "cause", List.of(), List.of(), false);

        assertThat(analysis.origin()).isEqualTo(AnalysisOrigin.REGULAR);
    }

    @Test
    void eightArgumentConstructorYieldsRegularEvenWithTheFallbackFieldValues() {
        AiAnalysis analysis = new AiAnalysis("p", "ns", "DEGRADED", "AI provider unavailable (circuit breaker open)",
                List.of("Retry after provider recovery"), List.of(), false, "unknown");

        assertThat(analysis.origin()).isEqualTo(AnalysisOrigin.REGULAR);
    }

    @Test
    void canonicalConstructorNormalizesNullToRegular() {
        AiAnalysis analysis = new AiAnalysis("p", "ns", "CRITICAL_FAILURE", "cause", List.of(), List.of(), true,
                "llama3.1", null);

        assertThat(analysis.origin()).isEqualTo(AnalysisOrigin.REGULAR);
    }

    @Test
    void fallbackOnlyWhenPassedExplicitly() {
        AiAnalysis analysis = new AiAnalysis("p", "ns", "DEGRADED", "cause", List.of(), List.of(), false,
                "unknown", AnalysisOrigin.FALLBACK);

        assertThat(analysis.origin()).isEqualTo(AnalysisOrigin.FALLBACK);
    }

    @Test
    void existingDefaultsAreUnchanged() {
        AiAnalysis analysis = new AiAnalysis("p", "ns", "HEALTHY", "cause", List.of(), null, false, " ", null);

        assertThat(analysis.modelUsed()).isEqualTo("unknown");
        assertThat(analysis.mcpToolsUsed()).isEmpty();
    }

    @Test
    void theEnumHasExactlyTwoValues() {
        assertThat(AnalysisOrigin.values()).containsExactly(AnalysisOrigin.REGULAR, AnalysisOrigin.FALLBACK);
    }
}
