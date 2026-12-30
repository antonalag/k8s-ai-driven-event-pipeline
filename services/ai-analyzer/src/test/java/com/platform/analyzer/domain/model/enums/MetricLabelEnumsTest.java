package com.platform.analyzer.domain.model.enums;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.1: every label enum has exactly the closed set of
 * {@code docs/contracts/pipeline-metrics.v1.yaml}, as label values (lower-case names; {@link PodPhase} as is).
 */
class MetricLabelEnumsTest {

    private static List<String> labels(Enum<?>[] values) {
        return Arrays.stream(values).map(v -> v.name().toLowerCase(Locale.ROOT)).toList();
    }

    @Test
    void podPhaseMatchesTheStatusLabel() {
        assertThat(Arrays.stream(PodPhase.values()).map(Enum::name).toList())
                .containsExactlyInAnyOrder("Failed", "Pending", "Unknown", "Running", "Succeeded");
    }

    @Test
    void processedOutcome() {
        assertThat(labels(ProcessedOutcome.values())).containsExactly("analyzed", "degraded", "resolved");
    }

    @Test
    void discardReason() {
        assertThat(labels(DiscardReason.values())).containsExactly("not_actionable", "cooldown", "analysis_failed");
    }

    @Test
    void aiProvider() {
        assertThat(labels(AiProvider.values())).containsExactly("ollama", "byok");
    }

    @Test
    void aiAnalysisOutcome() {
        assertThat(labels(AiAnalysisOutcome.values())).containsExactly("success", "error", "fallback");
    }

    @Test
    void remediationAction() {
        assertThat(labels(RemediationAction.values()))
                .containsExactly("restart_deployment", "scale_deployment", "fix_container_image", "unsupported");
    }

    @Test
    void remediationOutcome() {
        assertThat(labels(RemediationOutcome.values())).containsExactly("success", "failure", "circuit_open", "rejected");
    }

    @Test
    void dismissalOutcome() {
        assertThat(labels(DismissalOutcome.values()))
                .containsExactly("dismissed", "not_found", "already_resolved", "error");
    }

    @Test
    void handoffEventKind() {
        assertThat(labels(HandoffEventKind.values())).containsExactly("analysis_verdict", "lifecycle_change");
    }

    @Test
    void conceptsWithSimilarNamesStayDistinctTypes() {
        assertThat(AiAnalysisOutcome.FALLBACK.getDeclaringClass()).isNotEqualTo(AnalysisOrigin.FALLBACK.getDeclaringClass());
        assertThat(ProcessedOutcome.DEGRADED.getDeclaringClass()).isNotEqualTo(AnalysisOrigin.class);
    }
}
