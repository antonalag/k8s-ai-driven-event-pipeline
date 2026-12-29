package com.platform.analyzer.domain.model.entity;

import com.platform.analyzer.domain.exception.InvalidLifecycleEventException;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Task 2.4b/4.3: the transition rules live in the domain entity: terminal statuses are never left or replaced. */
@DisplayName("AnalysisLifecycle.transitionTo")
class AnalysisLifecycleTransitionTest {

    private static final AiAnalysis ANALYSIS = new AiAnalysis("pod", "ns", "v", "r", List.of());
    private static final LocalDateTime T1 = LocalDateTime.of(2026, 7, 30, 10, 20);
    private static final LocalDateTime T2 = LocalDateTime.of(2026, 7, 30, 10, 21);

    private static AnalysisLifecycle in(AnalysisStatus status) {
        return new AnalysisLifecycle("pod-1", ANALYSIS, status,
                status == AnalysisStatus.PENDING ? null : T1, status == AnalysisStatus.PENDING ? null : "first");
    }

    @Test
    @DisplayName("only DISMISSED and REMEDIATED are terminal")
    void terminalStatuses() {
        assertThat(AnalysisStatus.PENDING.isTerminal()).isFalse();
        assertThat(AnalysisStatus.DISMISSED.isTerminal()).isTrue();
        assertThat(AnalysisStatus.REMEDIATED.isTerminal()).isTrue();
    }

    @Test
    @DisplayName("PENDING moves to either terminal status and records time and reason")
    void pendingMovesToTerminal() {
        for (AnalysisStatus target : new AnalysisStatus[]{AnalysisStatus.DISMISSED, AnalysisStatus.REMEDIATED}) {
            AnalysisLifecycle lifecycle = in(AnalysisStatus.PENDING);
            assertThat(lifecycle.transitionTo(target, T2, "why")).isEqualTo(LifecycleUpdateOutcome.APPLIED);
            assertThat(lifecycle.getStatus()).isEqualTo(target);
            assertThat(lifecycle.getResolvedAt()).isEqualTo(T2);
            assertThat(lifecycle.getResolutionReason()).isEqualTo("why");
        }
    }

    @Test
    @DisplayName("the same terminal status again is ALREADY_APPLIED and leaves time and reason untouched")
    void sameTerminalIsAlreadyApplied() {
        for (AnalysisStatus status : new AnalysisStatus[]{AnalysisStatus.DISMISSED, AnalysisStatus.REMEDIATED}) {
            AnalysisLifecycle lifecycle = in(status);
            assertThat(lifecycle.transitionTo(status, T2, "second")).isEqualTo(LifecycleUpdateOutcome.ALREADY_APPLIED);
            assertThat(lifecycle.getStatus()).isEqualTo(status);
            assertThat(lifecycle.getResolvedAt()).isEqualTo(T1);
            assertThat(lifecycle.getResolutionReason()).isEqualTo("first");
        }
    }

    @Test
    @DisplayName("the other terminal status is REJECTED_TERMINAL and the stored one is preserved")
    void otherTerminalIsRejected() {
        AnalysisLifecycle dismissed = in(AnalysisStatus.DISMISSED);
        assertThat(dismissed.transitionTo(AnalysisStatus.REMEDIATED, T2, "x")).isEqualTo(LifecycleUpdateOutcome.REJECTED_TERMINAL);
        assertThat(dismissed.getStatus()).isEqualTo(AnalysisStatus.DISMISSED);
        assertThat(dismissed.getResolvedAt()).isEqualTo(T1);

        AnalysisLifecycle remediated = in(AnalysisStatus.REMEDIATED);
        assertThat(remediated.transitionTo(AnalysisStatus.DISMISSED, T2, "x")).isEqualTo(LifecycleUpdateOutcome.REJECTED_TERMINAL);
        assertThat(remediated.getStatus()).isEqualTo(AnalysisStatus.REMEDIATED);
    }

    @Test
    @DisplayName("a null or non-terminal target (in particular PENDING) is invalid for every current status")
    void nonTerminalTargetIsInvalid() {
        for (AnalysisStatus current : AnalysisStatus.values()) {
            assertThatThrownBy(() -> in(current).transitionTo(AnalysisStatus.PENDING, T2, "x"))
                    .isInstanceOf(InvalidLifecycleEventException.class);
            assertThatThrownBy(() -> in(current).transitionTo(null, T2, "x"))
                    .isInstanceOf(InvalidLifecycleEventException.class);
        }
    }

    @Provide
    Arbitrary<List<AnalysisStatus>> targets() {
        return Arbitraries.of(AnalysisStatus.DISMISSED, AnalysisStatus.REMEDIATED).list().ofMinSize(1).ofMaxSize(8);
    }

    @Property(tries = 300)
    void aTerminalStatusNeverChangesWhateverTheSequenceOfRequests(@ForAll("targets") List<AnalysisStatus> requests) {
        AnalysisLifecycle lifecycle = in(AnalysisStatus.PENDING);
        AnalysisStatus first = requests.get(0);
        int step = 0;
        for (AnalysisStatus target : requests) {
            LifecycleUpdateOutcome outcome = lifecycle.transitionTo(target, T1.plusMinutes(step), "step " + step);
            if (step == 0) {
                assertThat(outcome).isEqualTo(LifecycleUpdateOutcome.APPLIED);
            } else {
                assertThat(outcome).isEqualTo(target == first
                        ? LifecycleUpdateOutcome.ALREADY_APPLIED : LifecycleUpdateOutcome.REJECTED_TERMINAL);
            }
            assertThat(lifecycle.getStatus()).isEqualTo(first);
            assertThat(lifecycle.getResolvedAt()).isEqualTo(T1);
            assertThat(lifecycle.getResolutionReason()).isEqualTo("step 0");
            step++;
        }
    }
}
