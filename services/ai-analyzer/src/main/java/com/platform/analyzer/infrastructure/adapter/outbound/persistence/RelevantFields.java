package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Compares an existing document with the analysis being persisted to tell a redelivery (equal) from a collision
 * (different). Only the relevant fields are compared; lifecycle fields ({@code status}, {@code resolvedAt},
 * {@code resolutionReason}) and {@code labels} change after creation and are ignored, so an already dismissed
 * document is still a duplicate of its original event. Timestamps are compared at millisecond precision (the
 * precision of the identifier). The stored side is normalized like the incoming side (null collections are empty,
 * blank {@code modelUsed} is "unknown"), so documents written before the normalization compare correctly.
 */
final class RelevantFields {

    private RelevantFields() {
    }

    /** Names of the fields that differ, in a stable order; empty means "duplicate". */
    static List<String> differences(AiAnalysisDocument stored, PersistableAnalysis incoming) {
        AiAnalysis wanted = incoming.analysis();
        List<String> differing = new ArrayList<>();
        check(differing, "podName", stored.getPodName(), wanted.podName());
        check(differing, "namespace", stored.getNamespace(), wanted.namespace());
        check(differing, "verdict", stored.getVerdict(), wanted.verdict());
        check(differing, "rootCauseAnalysis", stored.getRootCauseAnalysis(), wanted.rootCauseAnalysis());
        check(differing, "recommendedActions", orEmpty(stored.getRecommendedActions()), orEmpty(wanted.recommendedActions()));
        check(differing, "mcpToolsUsed", orEmpty(stored.getMcpToolsUsed()), orEmpty(wanted.mcpToolsUsed()));
        check(differing, "mcpContextAvailable", stored.isMcpContextAvailable(), wanted.mcpContextAvailable());
        check(differing, "modelUsed", modelOf(stored.getModelUsed()), modelOf(wanted.modelUsed()));
        check(differing, "analyzedAt", millis(stored.getAnalyzedAt()), millis(incoming.analyzedAt()));
        check(differing, "sourceEventTimestamp", millis(stored.getSourceEventTimestamp()), millis(incoming.sourceEventTimestamp()));
        return differing;
    }

    private static void check(List<String> differing, String name, Object stored, Object wanted) {
        if (!Objects.equals(stored, wanted)) {
            differing.add(name);
        }
    }

    private static List<String> orEmpty(List<String> list) {
        return list == null ? List.of() : list;
    }

    private static String modelOf(String model) {
        return (model == null || model.isBlank()) ? "unknown" : model;
    }

    private static Instant millis(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MILLIS);
    }
}
