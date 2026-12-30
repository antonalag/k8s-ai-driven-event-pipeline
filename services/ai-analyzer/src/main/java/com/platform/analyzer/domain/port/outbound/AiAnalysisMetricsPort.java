package com.platform.analyzer.domain.port.outbound;

import com.platform.analyzer.domain.model.enums.AiAnalysisOutcome;
import com.platform.analyzer.domain.model.enums.AiProvider;

import java.time.Duration;

/**
 * Records the duration of one AI analysis attempt ({@code pipeline.ai.analysis.duration}). Implementations never
 * throw and never alter the caller's flow.
 */
public interface AiAnalysisMetricsPort {

    /**
     * Records one attempt. A {@code null} provider or outcome, or a {@code null}, zero or negative duration,
     * records nothing.
     */
    void record(AiProvider provider, AiAnalysisOutcome outcome, Duration duration);
}
