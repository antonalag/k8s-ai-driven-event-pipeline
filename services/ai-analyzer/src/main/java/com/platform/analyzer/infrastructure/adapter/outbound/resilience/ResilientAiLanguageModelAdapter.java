package com.platform.analyzer.infrastructure.adapter.outbound.resilience;

import com.platform.analyzer.domain.model.enums.AiAnalysisOutcome;
import com.platform.analyzer.domain.model.enums.AiProvider;
import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.EnrichedContext;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.domain.exception.AiAnalysisException;
import com.platform.analyzer.domain.port.outbound.AiAnalysisMetricsPort;
import com.platform.analyzer.domain.port.outbound.AiLanguageModelPort;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.util.List;

/**
 * Decorator that wraps a real AiLanguageModelPort adapter with Resilience4j
 * Circuit Breaker logic. Produces a degraded AiAnalysis on failure or open state.
 *
 * <p>Records the duration of each analysis attempt ({@code pipeline.ai.analysis.duration}, pipeline-observability
 * 20.2.3): {@code success} when the delegate returns, {@code error} when it throws {@link AiAnalysisException} or
 * {@link ResourceAccessException}, {@code fallback} when the circuit breaker does not permit the call. Exceptions this
 * decorator does not catch record no sample and propagate unchanged.
 */
public class ResilientAiLanguageModelAdapter implements AiLanguageModelPort {

    private static final Logger log = LoggerFactory.getLogger(ResilientAiLanguageModelAdapter.class);

    private static final String DEGRADED_VERDICT = "DEGRADED";
    private static final String DEGRADED_ROOT_CAUSE =
            "AI provider unavailable (circuit breaker open)";
    private static final List<String> DEGRADED_ACTIONS =
            List.of("Retry after provider recovery");

    private final AiLanguageModelPort delegate;
    private final CircuitBreaker circuitBreaker;
    private final AiAnalysisMetricsPort metrics;
    private final AiProvider provider;

    public ResilientAiLanguageModelAdapter(AiLanguageModelPort delegate,
                                           CircuitBreaker circuitBreaker,
                                           AiAnalysisMetricsPort metrics,
                                           AiProvider provider) {
        this.delegate = delegate;
        this.circuitBreaker = circuitBreaker;
        this.metrics = metrics;
        this.provider = provider;
    }

    @Override
    public AiAnalysis analyze(KubernetesEvent event, List<AiAnalysis> history, EnrichedContext context) {
        long start = System.nanoTime();
        try {
            AiAnalysis result = circuitBreaker.executeSupplier(() -> delegate.analyze(event, history, context));
            recordAttempt(AiAnalysisOutcome.SUCCESS, start);
            return result;
        } catch (CallNotPermittedException ex) {
            recordAttempt(AiAnalysisOutcome.FALLBACK, start);
            log.warn("Circuit breaker OPEN — generating degraded analysis. podName={}, cbState={}",
                    event.podName(), circuitBreaker.getState());
            return buildDegradedAnalysis(event);
        } catch (AiAnalysisException ex) {
            recordAttempt(AiAnalysisOutcome.ERROR, start);
            log.warn("AI provider failure — generating degraded analysis. podName={}, cause={}",
                    event.podName(), ex.getMessage());
            return buildDegradedAnalysis(event);
        } catch (ResourceAccessException ex) {
            recordAttempt(AiAnalysisOutcome.ERROR, start);
            log.warn("Network failure — generating degraded analysis. podName={}, cause={}",
                    event.podName(), ex.getMessage());
            return buildDegradedAnalysis(event);
        }
    }

    /** A zero or negative elapsed time is discarded by the metrics adapter (no sample). */
    private void recordAttempt(AiAnalysisOutcome outcome, long start) {
        metrics.record(provider, outcome, Duration.ofNanos(System.nanoTime() - start));
    }

    /**
     * Produces a valid degraded AiAnalysis in constant time (&lt;1ms).
     * Pure method — no I/O, no allocations beyond the record itself.
     * Explicitly sets Phase 15 metadata: mcpToolsUsed empty, mcpContextAvailable false.
     */
    public AiAnalysis buildDegradedAnalysis(KubernetesEvent event) {
        return new AiAnalysis(
                event.podName(),
                event.namespace(),
                DEGRADED_VERDICT,
                DEGRADED_ROOT_CAUSE,
                DEGRADED_ACTIONS,
                List.of(),
                false,
                "unknown",
                AnalysisOrigin.FALLBACK
        );
    }
}
