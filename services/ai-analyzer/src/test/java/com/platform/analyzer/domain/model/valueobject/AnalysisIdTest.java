package com.platform.analyzer.domain.model.valueobject;

import com.platform.analyzer.domain.exception.InvalidAnalysisEventException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("AnalysisId (task 2.1)")
class AnalysisIdTest {

    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");

    @Test
    @DisplayName("is podName-epochMillis of analyzedAt, the format of existing documents and of the UI")
    void format() {
        assertThat(AnalysisId.of("chaos-crashloop-pod", ANALYZED_AT).value())
                .isEqualTo("chaos-crashloop-pod-1785406530123");
        assertThat(AnalysisId.of("p", ANALYZED_AT)).hasToString("p-1785406530123");
    }

    @Test
    @DisplayName("sub-millisecond digits do not change the id; a different millisecond does")
    void millisecondTruncation() {
        assertThat(AnalysisId.of("p", Instant.parse("2026-07-30T10:15:30.123000000Z")))
                .isEqualTo(AnalysisId.of("p", Instant.parse("2026-07-30T10:15:30.123999999Z")));
        assertThat(AnalysisId.of("p", Instant.parse("2026-07-30T10:15:30.123999999Z")))
                .isNotEqualTo(AnalysisId.of("p", Instant.parse("2026-07-30T10:15:30.124000000Z")));
    }

    @Test
    @DisplayName("the same inputs always give the same id")
    void deterministic() {
        assertThat(AnalysisId.of("p", ANALYZED_AT)).isEqualTo(AnalysisId.of("p", ANALYZED_AT));
    }

    @Test
    @DisplayName("null analyzedAt is rejected, never replaced by the current time")
    void nullAnalyzedAt() {
        assertThatThrownBy(() -> AnalysisId.of("p", null))
                .isInstanceOf(InvalidAnalysisEventException.class);
    }

    @Test
    @DisplayName("null or blank podName is rejected")
    void blankPodName() {
        for (String podName : new String[]{null, "", "  ", "\t"}) {
            assertThatThrownBy(() -> AnalysisId.of(podName, ANALYZED_AT))
                    .isInstanceOf(InvalidAnalysisEventException.class);
        }
    }

    @Test
    @DisplayName("a blank id value cannot be constructed")
    void blankValue() {
        assertThatThrownBy(() -> new AnalysisId(" ")).isInstanceOf(InvalidAnalysisEventException.class);
        assertThatThrownBy(() -> new AnalysisId(null)).isInstanceOf(InvalidAnalysisEventException.class);
    }
}
