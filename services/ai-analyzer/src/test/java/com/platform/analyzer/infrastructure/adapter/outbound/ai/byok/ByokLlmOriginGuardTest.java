package com.platform.analyzer.infrastructure.adapter.outbound.ai.byok;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.infrastructure.config.jackson.SpringObjectMapperFixture;
import com.platform.analyzer.infrastructure.config.properties.ByokProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * T3 (pipeline-observability 20.2.0), BYOK: no field of the LLM JSON controls the structural origin.
 * Uses the application's Spring {@code ObjectMapper}; the production adapter is not modified.
 */
@Tag("Feature: pipeline-observability")
class ByokLlmOriginGuardTest {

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

    private static AiAnalysis analyzeWithLlmContent(String llmContent) {
        ByokPayloadMapper payloadMapper = mock(ByokPayloadMapper.class);
        ByokResponseExtractor extractor = mock(ByokResponseExtractor.class);
        when(payloadMapper.buildRequestBody(any(), any(), any(), anyString(), any())).thenReturn("body");
        when(extractor.extractContent(anyString(), any())).thenReturn(llmContent);
        ByokProperties properties = new ByokProperties(
                "https://api.example.invalid", "dummy-key", "gpt-4o-mini", ProviderType.OPENAI_COMPATIBLE);
        ByokLanguageModelAdapter adapter = new ByokLanguageModelAdapter(
                mock(RestClient.class), springMapper, payloadMapper, extractor, properties) {
            @Override
            protected String callProvider(Object requestBody) {
                return "raw-provider-response";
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
        AiAnalysis result = analyzeWithLlmContent(LLM_JSON.formatted("CRITICAL_FAILURE", extra));

        assertThat(result.origin()).isEqualTo(AnalysisOrigin.REGULAR);
        assertThat(result.verdict()).isEqualTo("CRITICAL_FAILURE");
        assertThat(result.modelUsed()).isEqualTo("gpt-4o-mini");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"origin\":\"FALLBACK\""})
    void anLlmVerdictDegradedIsStillRegular(String extra) {
        AiAnalysis result = analyzeWithLlmContent(LLM_JSON.formatted("DEGRADED", extra));

        assertThat(result.verdict()).isEqualTo("DEGRADED");
        assertThat(result.origin()).isEqualTo(AnalysisOrigin.REGULAR);
    }
}
