package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 3.5 (moved from 2.5): for any two records with the same id that differ in exactly one relevant field the
 * comparison reports a collision naming that field; equal records, or records that differ only inside the same
 * millisecond, report none.
 */
class RelevantFieldsProperties {

    private static final List<String> FIELDS = List.of("namespace", "verdict", "rootCauseAnalysis",
            "recommendedActions", "mcpToolsUsed", "mcpContextAvailable", "modelUsed", "sourceEventTimestamp");

    @Provide
    Arbitrary<String> words() {
        return Arbitraries.strings().alpha().numeric().ofMinLength(1).ofMaxLength(20);
    }

    @Provide
    Arbitrary<List<String>> lists() {
        return Arbitraries.strings().alpha().ofMinLength(1).ofMaxLength(10).list().ofMaxSize(3);
    }

    @Provide
    Arbitrary<Instant> instants() {
        return Arbitraries.longs().between(946_684_800L, 4_102_444_800L)
                .flatMap(s -> Arbitraries.integers().between(0, 999_999_999).map(n -> Instant.ofEpochSecond(s, n)));
    }

    private static PersistableAnalysis record(String ns, String verdict, String root, List<String> actions,
                                              List<String> tools, boolean ctx, String model, Instant at, Instant src) {
        return new PersistableAnalysis(new AiAnalysis("pod-a", ns, verdict, root, actions, tools, ctx, model), at, src);
    }

    @Property(tries = 500)
    void exactlyTheMutatedFieldIsReported(
            @ForAll("words") String ns, @ForAll("words") String verdict, @ForAll("words") String root,
            @ForAll("lists") List<String> actions, @ForAll("lists") List<String> tools,
            @ForAll boolean ctx, @ForAll("words") String model,
            @ForAll("instants") Instant at, @ForAll("instants") Instant src,
            @ForAll("fieldIndex") int fieldIndex) {
        PersistableAnalysis base = record(ns, verdict, root, actions, tools, ctx, model, at, src);
        AiAnalysisDocument stored = AiAnalysisDocument.from(base);
        assertThat(RelevantFields.differences(stored, base)).isEmpty();

        String field = FIELDS.get(fieldIndex);
        List<String> more = new ArrayList<>(actions);
        more.add("extra");
        List<String> moreTools = new ArrayList<>(tools);
        moreTools.add("extra");
        PersistableAnalysis mutated = switch (field) {
            case "namespace" -> record(ns + "x", verdict, root, actions, tools, ctx, model, at, src);
            case "verdict" -> record(ns, verdict + "x", root, actions, tools, ctx, model, at, src);
            case "rootCauseAnalysis" -> record(ns, verdict, root + "x", actions, tools, ctx, model, at, src);
            case "recommendedActions" -> record(ns, verdict, root, more, tools, ctx, model, at, src);
            case "mcpToolsUsed" -> record(ns, verdict, root, actions, moreTools, ctx, model, at, src);
            case "mcpContextAvailable" -> record(ns, verdict, root, actions, tools, !ctx, model, at, src);
            case "modelUsed" -> record(ns, verdict, root, actions, tools, ctx, model + "x", at, src);
            default -> record(ns, verdict, root, actions, tools, ctx, model, at, src.plusMillis(1));
        };

        assertThat(RelevantFields.differences(stored, mutated)).containsExactly(field);
    }

    @Property(tries = 300)
    void differencesInsideTheSameMillisecondAreNotDifferences(
            @ForAll("instants") Instant at, @ForAll("instants") Instant src) {
        PersistableAnalysis base = record("ns", "v", "r", List.of("a"), List.of(), false, "m", at, src);
        Instant sameMilliAt = Instant.ofEpochMilli(at.toEpochMilli()).plusNanos(999_999);
        Instant sameMilliSrc = Instant.ofEpochMilli(src.toEpochMilli()).plusNanos(1);
        PersistableAnalysis other = record("ns", "v", "r", List.of("a"), List.of(), false, "m", sameMilliAt, sameMilliSrc);

        assertThat(RelevantFields.differences(AiAnalysisDocument.from(base), other)).isEmpty();
    }

    @Provide
    Arbitrary<Integer> fieldIndex() {
        return Arbitraries.integers().between(0, FIELDS.size() - 1);
    }
}
