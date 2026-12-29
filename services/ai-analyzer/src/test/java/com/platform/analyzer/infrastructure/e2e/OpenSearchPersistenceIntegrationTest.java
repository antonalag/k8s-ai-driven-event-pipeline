package com.platform.analyzer.infrastructure.e2e;

import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.AiAnalysisDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Document-shape checks of the enriched AI analysis persistence (requirements 6.1-6.4 of
 * e2e-validation-diagnostic-calibration). No OpenSearch is needed.
 *
 * <p>The tests of that spec that asserted three internal retry attempts, silent failure after the retries and
 * an id derived from the clock were removed with the behavior they described (opensearch-persistence-reliability,
 * task 6.1); their successors are {@code OpenSearchAnalysisRepositoryCreateTest}, {@code AiAnalysisDocumentIdPropertyTest}
 * and {@code PersistenceNoRetryArchitectureTest}.
 */
@DisplayName("OpenSearch Persistence document shape")
class OpenSearchPersistenceIntegrationTest {

    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123Z");

    @Test
    @DisplayName("MCP metadata fields persisted correctly (Req 6.1, 6.2, 6.3)")
    void mcpMetadataFieldsPersistedCorrectly() {
        List<String> mcpTools = List.of("describe_pod", "get_events");
        AiAnalysis analysis = new AiAnalysis(
                "chaos-crashloop-pod",
                "chaos-validation",
                "CrashLoopBackOff",
                "Missing ConfigMap reference",
                List.of("kubectl describe pod chaos-crashloop-pod -n chaos-validation"),
                mcpTools,
                true
        );

        AiAnalysisDocument document = AiAnalysisDocument.from(PersistableAnalysis.local(analysis, ANALYZED_AT));

        assertThat(document.getMcpToolsUsed()).containsExactly("describe_pod", "get_events");
        assertThat(document.isMcpContextAvailable()).isTrue();
    }

    @Test
    @DisplayName("Labels field initialized as empty HashMap that can be populated (Req 6.4)")
    void labelsFieldInitializedAsEmptyHashMap() {
        AiAnalysis analysis = new AiAnalysis(
                "chaos-crashloop-pod",
                "chaos-validation",
                "CrashLoopBackOff",
                "Container crashes on startup",
                List.of("kubectl logs chaos-crashloop-pod -n chaos-validation"),
                List.of("describe_pod", "get_events", "get_logs"),
                true
        );

        AiAnalysisDocument document = AiAnalysisDocument.from(PersistableAnalysis.local(analysis, ANALYZED_AT));

        assertThat(document.getLabels()).isNotNull();
        assertThat(document.getLabels()).isEmpty();
        assertThat(document.getLabels()).isInstanceOf(HashMap.class);

        Map<String, String> labels = document.getLabels();
        labels.put("chaos-type", "crashloop");
        labels.put("phase", "e2e-validation");
        assertThat(document.getLabels()).containsEntry("chaos-type", "crashloop");
        assertThat(document.getLabels()).containsEntry("phase", "e2e-validation");
    }
}
