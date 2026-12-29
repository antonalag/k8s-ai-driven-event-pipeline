package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.JacksonUtils;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Characterization of the real wire format of the two message kinds that share the
 * {@code ai-analysis-events} topic. Task 1.2 of {@code opensearch-persistence-reliability}
 * (closes V2; supports V3 and Requirement 5.4 – 5.6).
 *
 * <p>The serializer and deserializers are configured exactly as in {@code application.properties}
 * and in the {@code @KafkaListener} properties of the two listeners: the producer uses Spring Kafka's
 * {@link JsonSerializer} with {@code spring.json.add.type.headers=true}; both listeners use
 * {@link JsonDeserializer} with {@code spring.json.use.type.headers=false} and a per-listener default type.
 * The fixtures under {@code fixtures/wire/} are the exact bytes produced by that serializer
 * for the events built in this class, so any change of the wire format fails the test.
 *
 * <p>This test characterizes current behavior; it does not change production code.
 */
@DisplayName("Wire format of ai-analysis-events payloads (task 1.2)")
class EventWireFormatCharacterizationTest {

    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final Instant SOURCE_TS = Instant.parse("2026-07-30T10:15:29.500Z");
    private static final Instant RESOLVED_AT = Instant.parse("2026-07-30T10:20:00.250Z");
    private static final long ANALYZED_AT_EPOCH_MILLI = 1785406530123L;

    private static final AiAnalysisEvent ANALYSIS_EVENT = new AiAnalysisEvent(
            "chaos-crashloop-pod", "chaos-validation", "CRITICAL_FAILURE",
            "Container exits: missing ConfigMap key",
            List.of("kubectl describe pod chaos-crashloop-pod -n chaos-validation"),
            List.of("describe_pod", "get_events"), true, "llama3.1", ANALYZED_AT, SOURCE_TS);

    private static final AnalysisLifecycleEvent LIFECYCLE_EVENT = new AnalysisLifecycleEvent(
            "chaos-crashloop-pod-" + ANALYZED_AT_EPOCH_MILLI, "chaos-crashloop-pod", "chaos-validation",
            "PENDING", "DISMISSED", "operator dismissed", RESOLVED_AT, "LIFECYCLE_CHANGE");

    // ── helpers ───────────────────────────────────────────────────────────────

    private static String fixture(String name) throws IOException {
        try (InputStream in = EventWireFormatCharacterizationTest.class
                .getResourceAsStream("/fixtures/wire/" + name)) {
            assertThat(in).as("fixture %s must exist", name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static byte[] serialize(Object value, Headers headers) {
        JsonSerializer<Object> serializer = new JsonSerializer<>();
        serializer.configure(Map.of("spring.json.add.type.headers", true), false);
        return serializer.serialize("ai-analysis-events", headers, value);
    }

    /** Deserializer configured like a listener: default type per listener, headers ignored. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static <T> T deserialize(String json, Class<T> defaultType, Headers headers) {
        JsonDeserializer deserializer = new JsonDeserializer();
        deserializer.configure(Map.of(
                "spring.json.value.default.type", defaultType.getName(),
                "spring.json.use.type.headers", false,
                "spring.json.trusted.packages", "*"), false);
        return (T) deserializer.deserialize("ai-analysis-events", headers,
                json.getBytes(StandardCharsets.UTF_8));
    }

    private static <T> T deserialize(String json, Class<T> defaultType) {
        return deserialize(json, defaultType, new RecordHeaders());
    }

    // ── reproducibility ───────────────────────────────────────────────────────

    @Test
    @DisplayName("Serializer output equals the committed fixtures byte for byte")
    void serializerOutputMatchesFixtures() throws IOException {
        assertThat(new String(serialize(ANALYSIS_EVENT, new RecordHeaders()), StandardCharsets.UTF_8))
                .isEqualTo(fixture("ai-analysis-event.json"));
        assertThat(new String(serialize(LIFECYCLE_EVENT, new RecordHeaders()), StandardCharsets.UTF_8))
                .isEqualTo(fixture("analysis-lifecycle-event.json"));
    }

    @Test
    @DisplayName("Producer adds __TypeId__ headers carrying the class names")
    void producerAddsTypeHeaders() {
        RecordHeaders analysisHeaders = new RecordHeaders();
        RecordHeaders lifecycleHeaders = new RecordHeaders();
        serialize(ANALYSIS_EVENT, analysisHeaders);
        serialize(LIFECYCLE_EVENT, lifecycleHeaders);
        assertThat(new String(analysisHeaders.lastHeader("__TypeId__").value(), StandardCharsets.UTF_8))
                .isEqualTo(AiAnalysisEvent.class.getName());
        assertThat(new String(lifecycleHeaders.lastHeader("__TypeId__").value(), StandardCharsets.UTF_8))
                .isEqualTo(AnalysisLifecycleEvent.class.getName());
    }

    // ── eventType discriminator facts (Requirement 5.4, 5.5) ───────────────────

    @Test
    @DisplayName("eventType is present only on the lifecycle payload")
    void eventTypeOnlyOnLifecycle() throws IOException {
        ObjectMapper mapper = JacksonUtils.enhancedObjectMapper();
        JsonNode lifecycle = mapper.readTree(fixture("analysis-lifecycle-event.json"));
        JsonNode analysis = mapper.readTree(fixture("ai-analysis-event.json"));
        assertThat(lifecycle.hasNonNull("eventType")).isTrue();
        assertThat(lifecycle.get("eventType").asText()).isEqualTo("LIFECYCLE_CHANGE");
        assertThat(analysis.has("eventType")).isFalse();
    }

    // ── Instant encoding (Requirement 5.6, V3) ────────────────────────────────

    @Test
    @DisplayName("Instant is written as numeric epoch seconds with nine fraction digits, not ISO-8601")
    void instantIsNumericEpochSecondsWithNanos() throws IOException {
        String json = fixture("ai-analysis-event.json");
        assertThat(json).contains("\"analyzedAt\":1785406530.123456789");
        assertThat(json).contains("\"sourceEventTimestamp\":1785406529.500000000");
        JsonNode node = JacksonUtils.enhancedObjectMapper().readTree(json);
        assertThat(node.get("analyzedAt").isNumber()).isTrue();
        assertThat(node.get("analyzedAt").isTextual()).isFalse();
    }

    @Test
    @DisplayName("Round trip keeps nanoseconds; epoch millis equals the value used in the document ID")
    void roundTripKeepsNanosAndMillis() throws IOException {
        AiAnalysisEvent read = deserialize(fixture("ai-analysis-event.json"), AiAnalysisEvent.class);
        assertThat(read).isEqualTo(ANALYSIS_EVENT);
        assertThat(read.analyzedAt()).isEqualTo(ANALYZED_AT);
        assertThat(read.analyzedAt().toEpochMilli()).isEqualTo(ANALYZED_AT_EPOCH_MILLI);
        assertThat(read.podName() + "-" + read.analyzedAt().toEpochMilli())
                .isEqualTo("chaos-crashloop-pod-1785406530123");
    }

    @Test
    @DisplayName("Consumer also accepts ISO-8601 text, integer seconds and short decimals for Instant")
    void consumerAcceptsOtherInstantEncodings() throws IOException {
        String base = fixture("ai-analysis-event.json");
        String numeric = "\"analyzedAt\":1785406530.123456789";

        AiAnalysisEvent iso = deserialize(
                base.replace(numeric, "\"analyzedAt\":\"2026-07-30T10:15:30.123456789Z\""), AiAnalysisEvent.class);
        assertThat(iso.analyzedAt()).isEqualTo(ANALYZED_AT);

        AiAnalysisEvent isoMillis = deserialize(
                base.replace(numeric, "\"analyzedAt\":\"2026-07-30T10:15:30.123Z\""), AiAnalysisEvent.class);
        assertThat(isoMillis.analyzedAt().toEpochMilli()).isEqualTo(ANALYZED_AT_EPOCH_MILLI);

        AiAnalysisEvent shortDecimal = deserialize(
                base.replace(numeric, "\"analyzedAt\":1785406530.123"), AiAnalysisEvent.class);
        assertThat(shortDecimal.analyzedAt().toEpochMilli()).isEqualTo(ANALYZED_AT_EPOCH_MILLI);

        AiAnalysisEvent wholeSeconds = deserialize(
                base.replace(numeric, "\"analyzedAt\":1785406530"), AiAnalysisEvent.class);
        assertThat(wholeSeconds.analyzedAt()).isEqualTo(Instant.ofEpochSecond(1785406530L));
    }

    @Test
    @DisplayName("Missing analyzedAt deserializes to null (basis of Requirement 1.4)")
    void missingAnalyzedAtIsNull() throws IOException {
        String withoutAnalyzedAt = fixture("ai-analysis-event.json")
                .replace("\"analyzedAt\":1785406530.123456789,", "");
        assertThat(withoutAnalyzedAt).doesNotContain("analyzedAt");
        assertThat(deserialize(withoutAnalyzedAt, AiAnalysisEvent.class).analyzedAt()).isNull();
    }

    // ── cross-consumption by the two listeners (V2, R8, R10) ───────────────────

    @Test
    @DisplayName("V2: a lifecycle payload read with the storage listener config becomes an AiAnalysisEvent with null analyzedAt and verdict")
    void lifecyclePayloadReadByStorageListenerConfig() throws IOException {
        // The producer also writes __TypeId__=AnalysisLifecycleEvent; the listener ignores it.
        RecordHeaders headers = new RecordHeaders();
        serialize(LIFECYCLE_EVENT, headers);

        AiAnalysisEvent seenByStorage = deserialize(
                fixture("analysis-lifecycle-event.json"), AiAnalysisEvent.class, headers);

        assertThat(seenByStorage.podName()).isEqualTo("chaos-crashloop-pod");
        assertThat(seenByStorage.namespace()).isEqualTo("chaos-validation");
        assertThat(seenByStorage.analyzedAt()).isNull();
        assertThat(seenByStorage.verdict()).isNull();
        assertThat(seenByStorage.rootCauseAnalysis()).isNull();
        assertThat(seenByStorage.recommendedActions()).isNull();
        assertThat(seenByStorage.mcpToolsUsed()).isNull();
        assertThat(seenByStorage.modelUsed()).isNull();
        assertThat(seenByStorage.sourceEventTimestamp()).isNull();
    }

    @Test
    @DisplayName("An analysis payload read with the lifecycle listener config has no eventType and is skipped by its filter")
    void analysisPayloadReadByLifecycleListenerConfig() throws IOException {
        RecordHeaders headers = new RecordHeaders();
        serialize(ANALYSIS_EVENT, headers);

        AnalysisLifecycleEvent seenByLifecycle = deserialize(
                fixture("ai-analysis-event.json"), AnalysisLifecycleEvent.class, headers);

        assertThat(seenByLifecycle.eventType()).isNull();
        assertThat("LIFECYCLE_CHANGE".equals(seenByLifecycle.eventType())).isFalse();
    }

    // ── JSON tree target for the storage listener (task 4.1 mechanism) ─────────

    @Test
    @DisplayName("JsonDeserializer can target JsonNode and the eventType rule separates the two kinds")
    void jsonTreeTargetAndDiscriminator() throws IOException {
        JsonNode lifecycleTree = deserialize(fixture("analysis-lifecycle-event.json"), JsonNode.class);
        JsonNode analysisTree = deserialize(fixture("ai-analysis-event.json"), JsonNode.class);

        assertThat(lifecycleTree).isInstanceOf(ObjectNode.class);
        assertThat(analysisTree).isInstanceOf(ObjectNode.class);
        assertThat(isAnalysisEvent(lifecycleTree)).isFalse();
        assertThat(isAnalysisEvent(analysisTree)).isTrue();
    }

    /**
     * FINDING (task 1.2): the JsonNode produced by the listener's JsonDeserializer holds fractional
     * seconds as a double. At 1.7e9 seconds a double has a resolution of about 240 ns, so converting that
     * tree to AiAnalysisEvent loses sub-millisecond digits and can change the epoch-millisecond value
     * used in the document ID.
     */
    @Test
    @DisplayName("FINDING: converting the JsonNode produced by the default deserializer loses nanosecond precision and can change epoch millis")
    void jsonNodeFromDefaultDeserializerLosesPrecision() throws IOException {
        ObjectMapper mapper = JacksonUtils.enhancedObjectMapper();

        // Fixture value: nanoseconds are altered, millis happen to survive.
        JsonNode tree = deserialize(fixture("ai-analysis-event.json"), JsonNode.class);
        AiAnalysisEvent viaTree = mapper.treeToValue(tree, AiAnalysisEvent.class);
        assertThat(viaTree.analyzedAt()).isNotEqualTo(ANALYZED_AT);

        // Boundary value 1 ns below a millisecond edge: the direct path keeps 123, the tree path yields 124.
        String boundary = fixture("ai-analysis-event.json")
                .replace("\"analyzedAt\":1785406530.123456789", "\"analyzedAt\":1785406530.123999999");
        AiAnalysisEvent direct = deserialize(boundary, AiAnalysisEvent.class);
        AiAnalysisEvent viaDefaultTree = mapper.treeToValue(
                deserialize(boundary, JsonNode.class), AiAnalysisEvent.class);
        assertThat(direct.analyzedAt().toEpochMilli()).isEqualTo(1785406530123L);
        assertThat(viaDefaultTree.analyzedAt().toEpochMilli()).isEqualTo(1785406530124L);
    }

    /**
     * Mechanism that keeps the exact value: read the payload as bytes/String and parse it with a mapper
     * that reads floats as BigDecimal. This is the fallback named in design section 7.3.
     */
    @Test
    @DisplayName("A tree parsed with USE_BIG_DECIMAL_FOR_FLOATS keeps nanoseconds and the same epoch millis as the direct path")
    void bigDecimalTreeIsExact() throws IOException {
        ObjectMapper exact = JacksonUtils.enhancedObjectMapper()
                .copy().enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

        JsonNode tree = exact.readTree(fixture("ai-analysis-event.json"));
        assertThat(isAnalysisEvent(tree)).isTrue();
        assertThat(exact.treeToValue(tree, AiAnalysisEvent.class)).isEqualTo(ANALYSIS_EVENT);

        String boundary = fixture("ai-analysis-event.json")
                .replace("\"analyzedAt\":1785406530.123456789", "\"analyzedAt\":1785406530.123999999");
        AiAnalysisEvent viaExactTree = exact.treeToValue(exact.readTree(boundary), AiAnalysisEvent.class);
        assertThat(viaExactTree).isEqualTo(deserialize(boundary, AiAnalysisEvent.class));
        assertThat(viaExactTree.analyzedAt().toEpochMilli()).isEqualTo(1785406530123L);

        assertThat(isAnalysisEvent(exact.readTree(fixture("analysis-lifecycle-event.json")))).isFalse();
    }

    @Test
    @DisplayName("A payload with a null or unknown eventType: null counts as analysis, any non-null value does not")
    void discriminatorEdgeCases() throws IOException {
        ObjectMapper mapper = JacksonUtils.enhancedObjectMapper();
        assertThat(isAnalysisEvent(mapper.readTree("{\"podName\":\"p\",\"eventType\":null}"))).isTrue();
        assertThat(isAnalysisEvent(mapper.readTree("{\"podName\":\"p\",\"eventType\":\"SOMETHING_ELSE\"}"))).isFalse();
        assertThat(isAnalysisEvent(mapper.readTree("{\"podName\":\"p\"}"))).isTrue();
    }

    /** The rule of Requirement 5.4: a non-null {@code eventType} means "not an analysis event". */
    private static boolean isAnalysisEvent(JsonNode payload) {
        return payload.isObject() && !payload.hasNonNull("eventType");
    }
}
