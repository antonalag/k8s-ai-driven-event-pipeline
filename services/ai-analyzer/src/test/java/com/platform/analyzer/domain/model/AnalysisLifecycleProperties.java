package com.platform.analyzer.domain.model;

import com.platform.analyzer.domain.model.entity.AnalysisLifecycle;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import net.jqwik.api.*;
import net.jqwik.api.constraints.NotBlank;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Property-based tests for AnalysisLifecycle entity.
 */
class AnalysisLifecycleProperties {

    // ─── Construction Invariants ─────────────────────────────────────

    @Property(tries = 100)
    @Label("Construction invariants")
    void constructionYieldsPendingWithNullResolvedFields(
            @ForAll @NotBlank String id,
            @ForAll("validAnalysis") AiAnalysis analysis) {

        AnalysisLifecycle lifecycle = new AnalysisLifecycle(id, analysis);

        assertThat(lifecycle.getStatus()).isEqualTo(AnalysisStatus.PENDING);
        assertThat(lifecycle.getResolvedAt()).isNull();
        assertThat(lifecycle.getResolutionReason()).isNull();
        assertThat(lifecycle.getId()).isEqualTo(id);
        assertThat(lifecycle.getAnalysis()).isSameAs(analysis);
    }


    // ─── Dismiss State Transition ────────────────────────────────────

    @Property(tries = 100)
    @Label("Dismiss state transition")
    void dismissTransitionsPendingToDismissedWithNonNullResolvedAt(
            @ForAll @NotBlank String id,
            @ForAll("validAnalysis") AiAnalysis analysis,
            @ForAll @NotBlank String reason) {

        AnalysisLifecycle lifecycle = new AnalysisLifecycle(id, analysis);
        LocalDateTime timestamp = LocalDateTime.now();

        lifecycle.dismiss(reason, timestamp);

        assertThat(lifecycle.getStatus()).isEqualTo(AnalysisStatus.DISMISSED);
        assertThat(lifecycle.getResolvedAt()).isNotNull();
        assertThat(lifecycle.getResolvedAt()).isEqualTo(timestamp);
    }


    // ─── Resolution Reason Defaulting ────────────────────────────────

    @Property(tries = 100)
    @Label("Resolution reason defaulting — null/blank defaults")
    void nullOrBlankReasonDefaultsToDismissedByOperator(
            @ForAll @NotBlank String id,
            @ForAll("validAnalysis") AiAnalysis analysis,
            @ForAll("nullOrBlankReason") String reason) {

        AnalysisLifecycle lifecycle = new AnalysisLifecycle(id, analysis);
        lifecycle.dismiss(reason, LocalDateTime.now());

        assertThat(lifecycle.getResolutionReason()).isEqualTo("Dismissed by operator");
    }

    @Property(tries = 100)
    @Label("Resolution reason defaulting — explicit reason preserved")
    void explicitReasonIsPreservedExactly(
            @ForAll @NotBlank String id,
            @ForAll("validAnalysis") AiAnalysis analysis,
            @ForAll @NotBlank String reason) {

        AnalysisLifecycle lifecycle = new AnalysisLifecycle(id, analysis);
        lifecycle.dismiss(reason, LocalDateTime.now());

        assertThat(lifecycle.getResolutionReason()).isEqualTo(reason);
    }


    // ─── Providers ───────────────────────────────────────────────────────────────

    @Provide
    Arbitrary<AiAnalysis> validAnalysis() {
        Arbitrary<String> podName = Arbitraries.strings()
                .alpha().numeric().withChars('-')
                .ofMinLength(1).ofMaxLength(50);
        Arbitrary<String> namespace = Arbitraries.strings()
                .alpha().numeric().withChars('-')
                .ofMinLength(1).ofMaxLength(30);
        Arbitrary<String> verdict = Arbitraries.of(
                "CrashLoopBackOff", "OOMKilled", "ImagePullBackOff", "HEALTHY", "DEGRADED");
        Arbitrary<String> rootCause = Arbitraries.strings()
                .alpha().numeric().withChars(' ', '.', ',')
                .ofMinLength(1).ofMaxLength(200);
        Arbitrary<List<String>> actions = Arbitraries.strings()
                .alpha().numeric().withChars(' ', '-')
                .ofMinLength(3).ofMaxLength(50)
                .list().ofMinSize(0).ofMaxSize(3);

        return Combinators.combine(podName, namespace, verdict, rootCause, actions)
                .as(AiAnalysis::new);
    }

    @Provide
    Arbitrary<String> nullOrBlankReason() {
        return Arbitraries.of(null, "", "   ", "\t", "\n");
    }
}
