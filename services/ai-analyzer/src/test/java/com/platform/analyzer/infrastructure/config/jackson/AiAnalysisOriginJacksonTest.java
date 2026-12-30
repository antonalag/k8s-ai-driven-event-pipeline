package com.platform.analyzer.infrastructure.config.jackson;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * T4 (pipeline-observability 20.2.0): the application's Spring {@code ObjectMapper} ignores the structural
 * {@code origin} of {@link AiAnalysis} in both directions.
 */
@Tag("Feature: pipeline-observability")
class AiAnalysisOriginJacksonTest {

    private static final List<String> FIELDS_BEFORE_ORIGIN = List.of(
            "podName", "namespace", "verdict", "rootCauseAnalysis", "recommendedActions",
            "mcpToolsUsed", "mcpContextAvailable", "modelUsed");

    private static final String BASE_JSON = """
            {"podName":"api-7d9f8b-xkp2q","namespace":"prod","verdict":"CRITICAL_FAILURE",\
            "rootCauseAnalysis":"OOMKilled","recommendedActions":["Increase memory"]%s}""";

    private static ObjectMapper mapper;

    @BeforeAll
    static void springMapper() {
        mapper = SpringObjectMapperFixture.springObjectMapper();
    }

    @Test
    void theSpringMapperRegistersTheApplicationMixin() {
        assertThat(mapper.findMixInClassFor(AiAnalysis.class)).isEqualTo(AiAnalysisMixin.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ",\"origin\":\"FALLBACK\"",
            ",\"origin\":\"REGULAR\"",
            ",\"origin\":\"x\"",
            ",\"origin\":null",
            ",\"origin\":42",
            ",\"origin\":{\"value\":\"FALLBACK\"}",
            ",\"origin\":[\"FALLBACK\"]",
            ",\"degraded\":true",
            ""})
    void deserializationIgnoresAnyOriginValueAndNeverFails(String extra) throws Exception {
        AiAnalysis parsed = mapper.readValue(BASE_JSON.formatted(extra), AiAnalysis.class);

        assertThat(parsed.origin()).isEqualTo(AnalysisOrigin.REGULAR);
        assertThat(parsed.podName()).isEqualTo("api-7d9f8b-xkp2q");
        assertThat(parsed.verdict()).isEqualTo("CRITICAL_FAILURE");
        assertThat(parsed.recommendedActions()).containsExactly("Increase memory");
    }

    @ParameterizedTest
    @ValueSource(strings = {"REGULAR", "FALLBACK"})
    void serializationNeverWritesOriginAndKeepsTheExistingFields(String origin) throws Exception {
        AiAnalysis analysis = new AiAnalysis("api-7d9f8b-xkp2q", "prod", "DEGRADED", "cause", List.of("a"),
                List.of(), false, "unknown", AnalysisOrigin.valueOf(origin));

        JsonNode json = mapper.readTree(mapper.writeValueAsString(analysis));

        List<String> names = new ArrayList<>();
        json.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactlyInAnyOrderElementsOf(FIELDS_BEFORE_ORIGIN);
        assertThat(json.has("origin")).isFalse();
    }

    @Test
    void prettyPrintedDiagnosticJsonDoesNotContainOrigin() throws Exception {
        AiAnalysis fallback = new AiAnalysis("api-7d9f8b-xkp2q", "prod", "DEGRADED", "cause", List.of("a"),
                List.of(), false, "unknown", AnalysisOrigin.FALLBACK);

        // Same writer as PodEventConsumer.prettyPrint
        String pretty = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(fallback);

        assertThat(pretty).doesNotContain("origin").doesNotContain("FALLBACK");
    }

    /** Replica of the mixin before 20.2.0 (no origin guard): negative control showing that the guard is needed. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    abstract static class MixinWithoutOriginGuard {
    }

    @Test
    void negativeControlWithoutTheGuardTheLlmJsonWouldControlOrBreakParsing() throws Exception {
        ObjectMapper unguarded = new ObjectMapper().addMixIn(AiAnalysis.class, MixinWithoutOriginGuard.class);

        assertThatThrownBy(() -> unguarded.readValue(BASE_JSON.formatted(",\"origin\":\"x\""), AiAnalysis.class))
                .isInstanceOf(JsonProcessingException.class);
        assertThat(unguarded.readValue(BASE_JSON.formatted(",\"origin\":\"FALLBACK\""), AiAnalysis.class).origin())
                .isEqualTo(AnalysisOrigin.FALLBACK);
    }

    @Test
    void roundTripOfAFallbackResultYieldsARegularResult() throws Exception {
        AiAnalysis fallback = new AiAnalysis("api-7d9f8b-xkp2q", "prod", "DEGRADED", "cause", List.of("a"),
                List.of(), false, "unknown", AnalysisOrigin.FALLBACK);

        AiAnalysis copy = mapper.readValue(mapper.writeValueAsString(fallback), AiAnalysis.class);

        assertThat(copy.origin()).isEqualTo(AnalysisOrigin.REGULAR);
    }
}
