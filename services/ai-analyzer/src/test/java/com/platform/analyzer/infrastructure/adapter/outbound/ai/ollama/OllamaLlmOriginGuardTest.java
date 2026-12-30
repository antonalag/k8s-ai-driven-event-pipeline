package com.platform.analyzer.infrastructure.adapter.outbound.ai.ollama;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.infrastructure.config.jackson.SpringObjectMapperFixture;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * T3 (pipeline-observability 20.2.0), Ollama: no field of the LLM JSON controls the structural origin.
 * Uses the application's Spring {@code ObjectMapper}; the production adapter is not modified.
 */
@Tag("Feature: pipeline-observability")
class OllamaLlmOriginGuardTest {

    private static final KubernetesEvent EVENT =
            new KubernetesEvent("api-7d9f8b-xkp2q", "prod", PodPhase.Failed, Instant.parse("2026-01-01T00:00:00Z"));

    private static final String LLM_JSON = """
            {"podName":"api-7d9f8b-xkp2q","namespace":"prod","verdict":"%s",\
            "rootCauseAnalysis":"OOMKilled","recommendedActions":["Increase memory"]%s}""";

    private static ObjectMapper springMapper;

    @BeforeAll
    static void mapper() {
        springMapper = SpringObjectMapperFixture.springObjectMapper();
    }

    private static AiAnalysis analyzeWithLlmResponse(String llmText) {
        OllamaLanguageModelAdapter adapter = new OllamaLanguageModelAdapter(
                mock(RestClient.class), springMapper, "llama3.1", "http://localhost:11434") {
            @Override
            protected OllamaResponse callOllama(OllamaRequest request) {
                return new OllamaResponse(llmText);
            }
        };
        return adapter.analyze(EVENT, List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ",\"origin\":\"FALLBACK\"",
            ",\"degraded\":true",
            ",\"origin\":\"x\"",
            ",\"origin\":42",
            ""})
    void noLlmFieldControlsTheOriginAndParsingBehavesAsToday(String extra) {
        AiAnalysis result = analyzeWithLlmResponse(LLM_JSON.formatted("CRITICAL_FAILURE", extra));

        assertThat(result.origin()).isEqualTo(AnalysisOrigin.REGULAR);
        assertThat(result.verdict()).isEqualTo("CRITICAL_FAILURE");
        assertThat(result.modelUsed()).isEqualTo("llama3.1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"origin\":\"FALLBACK\""})
    void anLlmVerdictDegradedIsStillRegular(String extra) {
        AiAnalysis result = analyzeWithLlmResponse(LLM_JSON.formatted("DEGRADED", extra));

        assertThat(result.verdict()).isEqualTo("DEGRADED");
        assertThat(result.origin()).isEqualTo(AnalysisOrigin.REGULAR);
    }
}
