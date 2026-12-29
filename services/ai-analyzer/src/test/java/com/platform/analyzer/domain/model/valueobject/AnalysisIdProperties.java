package com.platform.analyzer.domain.model.valueobject;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Task 2.5: determinism, format and millisecond truncation of {@link AnalysisId}. */
class AnalysisIdProperties {

    @Provide
    Arbitrary<String> podNames() {
        return Arbitraries.strings().withCharRange('a', 'z').withChars('-', '0', '1', '2', '3').ofMinLength(1).ofMaxLength(40)
                .filter(s -> !s.isBlank());
    }

    @Provide
    Arbitrary<Instant> instants() {
        return Arbitraries.longs().between(946_684_800L, 4_102_444_800L)
                .flatMap(seconds -> Arbitraries.integers().between(0, 999_999_999)
                        .map(nanos -> Instant.ofEpochSecond(seconds, nanos)));
    }

    @Property(tries = 500)
    void idHasTheDocumentedFormatAndIsDeterministic(@ForAll("podNames") String podName, @ForAll("instants") Instant analyzedAt) {
        AnalysisId first = AnalysisId.of(podName, analyzedAt);
        AnalysisId second = AnalysisId.of(podName, Instant.ofEpochSecond(analyzedAt.getEpochSecond(), analyzedAt.getNano()));

        assertThat(first).isEqualTo(second);
        assertThat(first.value()).isEqualTo(podName + "-" + analyzedAt.toEpochMilli());
        assertThat(first.value()).startsWith(podName + "-");
        assertThat(first.value().substring(podName.length() + 1)).matches("\\d+");
    }

    @Property(tries = 500)
    void instantsInTheSameMillisecondGiveTheSameIdAndOtherMillisecondsDoNot(
            @ForAll("podNames") String podName, @ForAll("instants") Instant analyzedAt,
            @ForAll("subMillisecondShift") int shiftNanos) {
        Instant sameMilli = Instant.ofEpochSecond(analyzedAt.getEpochSecond(),
                (analyzedAt.getNano() / 1_000_000) * 1_000_000 + Math.floorMod(shiftNanos, 1_000_000));
        Instant nextMilli = Instant.ofEpochMilli(analyzedAt.toEpochMilli() + 1);

        assertThat(AnalysisId.of(podName, sameMilli)).isEqualTo(AnalysisId.of(podName, analyzedAt));
        assertThat(AnalysisId.of(podName, nextMilli)).isNotEqualTo(AnalysisId.of(podName, analyzedAt));
    }

    @Provide
    Arbitrary<Integer> subMillisecondShift() {
        return Arbitraries.integers().between(0, 999_999);
    }
}
