package com.platform.analyzer.domain.model.valueobject;

import com.platform.analyzer.domain.exception.InvalidAnalysisEventException;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;

import java.time.Instant;
import java.util.List;

/**
 * An analysis together with the identity data needed to persist it create-only.
 *
 * <p>Two factories, one per write route: {@link #fromEvent(AiAnalysisEvent)} for events consumed from the
 * topic and {@link #local(AiAnalysis, Instant)} for records generated locally (the instant is supplied
 * by the caller; this class never reads a clock). Both validate identity ({@link AnalysisId#of}) and
 * normalize nullable collections. {@code modelUsed} and {@code mcpToolsUsed} are normalized by
 * {@link AiAnalysis} itself and are not normalized again here.
 */
public record PersistableAnalysis(AiAnalysis analysis, Instant analyzedAt, Instant sourceEventTimestamp) {

    public PersistableAnalysis {
        if (analysis == null) {
            throw new InvalidAnalysisEventException("analysis must not be null");
        }
        AnalysisId.of(analysis.podName(), analyzedAt);
        if (analysis.recommendedActions() == null) {
            analysis = new AiAnalysis(analysis.podName(), analysis.namespace(), analysis.verdict(),
                    analysis.rootCauseAnalysis(), List.of(), analysis.mcpToolsUsed(),
                    analysis.mcpContextAvailable(), analysis.modelUsed());
        }
    }

    /** Route E: identity and timestamps come from the event; nothing is completed. */
    public static PersistableAnalysis fromEvent(AiAnalysisEvent event) {
        if (event == null) {
            throw new InvalidAnalysisEventException("event must not be null");
        }
        AiAnalysis analysis = new AiAnalysis(
                event.podName(), event.namespace(), event.verdict(), event.rootCauseAnalysis(),
                event.recommendedActions(), event.mcpToolsUsed(), event.mcpContextAvailable(), event.modelUsed());
        return new PersistableAnalysis(analysis, event.analyzedAt(), event.sourceEventTimestamp());
    }

    /** Record generated locally by the remediation flow (HEALTHY verdict); there is no source event, so its timestamp is {@code null}. */
    public static PersistableAnalysis local(AiAnalysis analysis, Instant analyzedAt) {
        return new PersistableAnalysis(analysis, analyzedAt, null);
    }

    public AnalysisId id() {
        return AnalysisId.of(analysis.podName(), analyzedAt);
    }
}
