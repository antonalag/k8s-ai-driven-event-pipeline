package com.platform.analyzer.infrastructure.adapter.outbound.resilience;

import com.platform.analyzer.domain.model.enums.AiProvider;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerAiAnalysisMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.platform.analyzer.domain.exception.AiAnalysisException;
import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.domain.port.outbound.AiLanguageModelPort;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T2 (pipeline-observability 20.2.0): the three fallback paths of the decorator yield
 * {@link AnalysisOrigin#FALLBACK}; a successful delegate result is returned unchanged as
 * {@link AnalysisOrigin#REGULAR}; the other fields of the degraded result are unchanged.
 */
@Tag("Feature: pipeline-observability")
class ResilientAiLanguageModelAdapterOriginTest {

    private static final KubernetesEvent EVENT =
            new KubernetesEvent("api-7d9f8b-xkp2q", "prod", PodPhase.Failed, Instant.parse("2026-01-01T00:00:00Z"));

    private static final AiAnalysis DELEGATE_RESULT = new AiAnalysis("api-7d9f8b-xkp2q", "prod", "DEGRADED",
            "LLM text that happens to say DEGRADED", List.of("x"), List.of("describe_pod"), true, "llama3.1");

    private static ResilientAiLanguageModelAdapter adapter(AiLanguageModelPort delegate, CircuitBreaker breaker) {
        return new ResilientAiLanguageModelAdapter(delegate, breaker, new MicrometerAiAnalysisMetrics(new SimpleMeterRegistry()), AiProvider.OLLAMA);
    }

    private static void assertDegradedFieldsUnchanged(AiAnalysis result) {
        assertThat(result.podName()).isEqualTo("api-7d9f8b-xkp2q");
        assertThat(result.namespace()).isEqualTo("prod");
        assertThat(result.verdict()).isEqualTo("DEGRADED");
        assertThat(result.rootCauseAnalysis()).isEqualTo("AI provider unavailable (circuit breaker open)");
        assertThat(result.recommendedActions()).containsExactly("Retry after provider recovery");
        assertThat(result.mcpToolsUsed()).isEmpty();
        assertThat(result.mcpContextAvailable()).isFalse();
        assertThat(result.modelUsed()).isEqualTo("unknown");
    }

    @Test
    void buildDegradedAnalysisYieldsFallback() {
        AiAnalysis result = adapter((e, h, c) -> DELEGATE_RESULT, CircuitBreaker.ofDefaults("t"))
                .buildDegradedAnalysis(EVENT);

        assertThat(result.origin()).isEqualTo(AnalysisOrigin.FALLBACK);
        assertDegradedFieldsUnchanged(result);
    }

    @Test
    void openCircuitYieldsFallback() {
        CircuitBreaker breaker = CircuitBreaker.ofDefaults("t");
        breaker.transitionToOpenState();

        AiAnalysis result = adapter((e, h, c) -> DELEGATE_RESULT, breaker).analyze(EVENT, List.of());

        assertThat(result.origin()).isEqualTo(AnalysisOrigin.FALLBACK);
        assertDegradedFieldsUnchanged(result);
    }

    @Test
    void aiAnalysisExceptionYieldsFallback() {
        AiAnalysis result = adapter((e, h, c) -> {
            throw new AiAnalysisException("provider failure");
        }, CircuitBreaker.ofDefaults("t")).analyze(EVENT, List.of());

        assertThat(result.origin()).isEqualTo(AnalysisOrigin.FALLBACK);
        assertDegradedFieldsUnchanged(result);
    }

    @Test
    void resourceAccessExceptionYieldsFallback() {
        AiAnalysis result = adapter((e, h, c) -> {
            throw new ResourceAccessException("network failure");
        }, CircuitBreaker.ofDefaults("t")).analyze(EVENT, List.of());

        assertThat(result.origin()).isEqualTo(AnalysisOrigin.FALLBACK);
        assertDegradedFieldsUnchanged(result);
    }

    @Test
    void successReturnsTheDelegateResultUnchangedAsRegular() {
        AiAnalysis result = adapter((e, h, c) -> DELEGATE_RESULT, CircuitBreaker.ofDefaults("t"))
                .analyze(EVENT, List.of());

        assertThat(result).isSameAs(DELEGATE_RESULT);
        assertThat(result.origin()).isEqualTo(AnalysisOrigin.REGULAR);
    }
}
