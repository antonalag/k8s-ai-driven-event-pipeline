package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import net.jqwik.api.*;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Property 5 (replaces the version of e2e-validation-diagnostic-calibration that derived the id from the clock):
 * the document id is {podName}-{epoch milliseconds of the supplied analyzedAt}, and the document carries
 * exactly the supplied analyzedAt. No clock is involved.
 */
class AiAnalysisDocumentIdPropertyTest {

    @Property(tries = 100)
    void documentIdIsDerivedFromTheSuppliedAnalyzedAt(
            @ForAll("randomPodName") String podName,
            @ForAll("randomNamespace") String namespace,
            @ForAll("randomVerdict") String verdict,
            @ForAll("randomActions") List<String> actions,
            @ForAll("randomInstant") Instant analyzedAt
    ) {
        AiAnalysisDocument doc = AiAnalysisDocument.from(PersistableAnalysis.local(
                new AiAnalysis(podName, namespace, verdict, "root cause", actions), analyzedAt));

        assertThat(doc.getPodName()).isEqualTo(podName);
        assertThat(doc.getAnalyzedAt()).isEqualTo(analyzedAt);
        assertThat(doc.getId()).isEqualTo(podName + "-" + analyzedAt.toEpochMilli());
        assertThat(doc.getId()).startsWith(podName + "-");
        assertThat(doc.getId().substring(podName.length() + 1)).matches("\\d+");
        assertThat(doc.getStatus()).isEqualTo("PENDING");
    }

    @Property(tries = 100)
    void sameInputsGiveTheSameDocumentId(
            @ForAll("randomPodName") String podName, @ForAll("randomInstant") Instant analyzedAt) {
        AiAnalysis analysis = new AiAnalysis(podName, "ns", "HEALTHY", "r", List.of());
        assertThat(AiAnalysisDocument.from(PersistableAnalysis.local(analysis, analyzedAt)).getId())
                .isEqualTo(AiAnalysisDocument.from(PersistableAnalysis.local(analysis, analyzedAt)).getId());
    }

    @Provide
    Arbitrary<String> randomPodName() {
        return Arbitraries.strings().alpha().numeric().withChars('-').ofMinLength(1).ofMaxLength(63)
                .filter(s -> !s.isBlank());
    }

    @Provide
    Arbitrary<String> randomNamespace() {
        return Arbitraries.strings().alpha().numeric().withChars('-').ofMinLength(1).ofMaxLength(63);
    }

    @Provide
    Arbitrary<String> randomVerdict() {
        return Arbitraries.of("HEALTHY", "TRANSIENT_ISSUE", "CRITICAL_FAILURE", "DEGRADED");
    }

    @Provide
    Arbitrary<List<String>> randomActions() {
        return Arbitraries.strings().alpha().numeric().withChars(' ', '-', '/').ofMinLength(5).ofMaxLength(100)
                .list().ofMinSize(1).ofMaxSize(5);
    }

    @Provide
    Arbitrary<Instant> randomInstant() {
        return Arbitraries.longs().between(946_684_800L, 4_102_444_800L)
                .flatMap(s -> Arbitraries.integers().between(0, 999_999_999).map(n -> Instant.ofEpochSecond(s, n)));
    }
}
