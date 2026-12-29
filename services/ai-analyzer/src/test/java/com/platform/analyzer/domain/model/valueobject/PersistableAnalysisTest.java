package com.platform.analyzer.domain.model.valueobject;

import com.platform.analyzer.domain.exception.InvalidAnalysisEventException;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("PersistableAnalysis (task 2.1)")
class PersistableAnalysisTest {

    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final Instant SOURCE_TS = Instant.parse("2026-07-30T10:15:29.500Z");

    private static AiAnalysisEvent event(String podName, List<String> actions, List<String> tools,
                                         String modelUsed, Instant analyzedAt) {
        return new AiAnalysisEvent(podName, "ns", "CRITICAL_FAILURE", "root cause", actions, tools,
                true, modelUsed, analyzedAt, SOURCE_TS);
    }

    @Test
    @DisplayName("fromEvent keeps identity and timestamps from the event and maps every field")
    void fromEventMapsEverything() {
        PersistableAnalysis persistable = PersistableAnalysis.fromEvent(
                event("pod-a", List.of("kubectl get pods"), List.of("describe_pod"), "llama3.1", ANALYZED_AT));

        assertThat(persistable.analyzedAt()).isEqualTo(ANALYZED_AT);
        assertThat(persistable.sourceEventTimestamp()).isEqualTo(SOURCE_TS);
        assertThat(persistable.id().value()).isEqualTo("pod-a-1785406530123");
        AiAnalysis analysis = persistable.analysis();
        assertThat(analysis.podName()).isEqualTo("pod-a");
        assertThat(analysis.namespace()).isEqualTo("ns");
        assertThat(analysis.verdict()).isEqualTo("CRITICAL_FAILURE");
        assertThat(analysis.rootCauseAnalysis()).isEqualTo("root cause");
        assertThat(analysis.recommendedActions()).containsExactly("kubectl get pods");
        assertThat(analysis.mcpToolsUsed()).containsExactly("describe_pod");
        assertThat(analysis.mcpContextAvailable()).isTrue();
        assertThat(analysis.modelUsed()).isEqualTo("llama3.1");
    }

    @Test
    @DisplayName("null recommendedActions and mcpToolsUsed become empty lists; null or blank modelUsed becomes \"unknown\"")
    void normalization() {
        PersistableAnalysis nulls = PersistableAnalysis.fromEvent(event("pod-a", null, null, null, ANALYZED_AT));
        assertThat(nulls.analysis().recommendedActions()).isEmpty();
        assertThat(nulls.analysis().mcpToolsUsed()).isEmpty();
        assertThat(nulls.analysis().modelUsed()).isEqualTo("unknown");

        PersistableAnalysis blank = PersistableAnalysis.fromEvent(event("pod-a", List.of(), List.of(), "  ", ANALYZED_AT));
        assertThat(blank.analysis().modelUsed()).isEqualTo("unknown");
    }

    @Test
    @DisplayName("normalization of the persistable equals the normalization of the existing AiAnalysis record (not duplicated)")
    void normalizationIsTheDomainRecordsOwn() {
        AiAnalysis viaRecord = new AiAnalysis("pod-a", "ns", "v", "r", List.of(), null, false, null);
        PersistableAnalysis viaPersistable = PersistableAnalysis.fromEvent(
                new AiAnalysisEvent("pod-a", "ns", "v", "r", List.of(), null, false, null, ANALYZED_AT, null));
        assertThat(viaPersistable.analysis()).isEqualTo(viaRecord);
    }

    @Test
    @DisplayName("null analyzedAt is a permanent failure and is never replaced by the current time")
    void nullAnalyzedAtIsRejected() {
        assertThatThrownBy(() -> PersistableAnalysis.fromEvent(event("pod-a", List.of(), List.of(), "m", null)))
                .isInstanceOf(InvalidAnalysisEventException.class);
        assertThatThrownBy(() -> PersistableAnalysis.local(
                new AiAnalysis("pod-a", "ns", "HEALTHY", "r", List.of()), null))
                .isInstanceOf(InvalidAnalysisEventException.class);
    }

    @Test
    @DisplayName("null or blank podName, and null event or analysis, are rejected")
    void invalidInputs() {
        assertThatThrownBy(() -> PersistableAnalysis.fromEvent(event(null, List.of(), List.of(), "m", ANALYZED_AT)))
                .isInstanceOf(InvalidAnalysisEventException.class);
        assertThatThrownBy(() -> PersistableAnalysis.fromEvent(event("  ", List.of(), List.of(), "m", ANALYZED_AT)))
                .isInstanceOf(InvalidAnalysisEventException.class);
        assertThatThrownBy(() -> PersistableAnalysis.fromEvent(null))
                .isInstanceOf(InvalidAnalysisEventException.class);
        assertThatThrownBy(() -> PersistableAnalysis.local(null, ANALYZED_AT))
                .isInstanceOf(InvalidAnalysisEventException.class);
    }

    @Test
    @DisplayName("local keeps the supplied instant, has no source timestamp and normalizes null actions")
    void localFactory() {
        PersistableAnalysis persistable = PersistableAnalysis.local(
                new AiAnalysis("deploy-remediated-resolved", "ns", "HEALTHY", "Remediated", null, List.of(), false, "unknown"),
                ANALYZED_AT);

        assertThat(persistable.analyzedAt()).isEqualTo(ANALYZED_AT);
        assertThat(persistable.sourceEventTimestamp()).isNull();
        assertThat(persistable.analysis().recommendedActions()).isEmpty();
        assertThat(persistable.id().value()).isEqualTo("deploy-remediated-resolved-1785406530123");
    }

    @Test
    @DisplayName("an event with a null sourceEventTimestamp is accepted: only podName and analyzedAt define identity")
    void sourceTimestampIsOptional() {
        PersistableAnalysis persistable = PersistableAnalysis.fromEvent(
                new AiAnalysisEvent("pod-a", "ns", "v", "r", List.of(), List.of(), false, "m", ANALYZED_AT, null));
        assertThat(persistable.sourceEventTimestamp()).isNull();
    }
}
