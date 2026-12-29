package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.exception.InvalidAnalysisEventException;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.AnalysisId;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisMessageReader.AnalysisMessage;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisMessageReader.Message;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisMessageReader.NonAnalysisMessage;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.JacksonUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Task 4.1a: the payload reader (not wired into any listener). Fixtures are the real producer output (task 1.2). */
@DisplayName("AnalysisMessageReader (task 4.1a)")
class AnalysisMessageReaderTest {

    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final AiAnalysisEvent EXPECTED = new AiAnalysisEvent(
            "chaos-crashloop-pod", "chaos-validation", "CRITICAL_FAILURE",
            "Container exits: missing ConfigMap key",
            List.of("kubectl describe pod chaos-crashloop-pod -n chaos-validation"),
            List.of("describe_pod", "get_events"), true, "llama3.1",
            ANALYZED_AT, Instant.parse("2026-07-30T10:15:29.500Z"));

    private final AnalysisMessageReader reader = new AnalysisMessageReader();

    private static String fixture(String name) throws IOException {
        try (InputStream in = AnalysisMessageReaderTest.class.getResourceAsStream("/fixtures/wire/" + name)) {
            assertThat(in).as("fixture %s", name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private Message read(String json) {
        return reader.read(json.getBytes(StandardCharsets.UTF_8));
    }

    private AiAnalysisEvent analysis(String json) {
        Message message = read(json);
        assertThat(message).isInstanceOf(AnalysisMessage.class);
        return ((AnalysisMessage) message).event();
    }

    @Test
    @DisplayName("analysis fixture is read exactly: all fields, nine fraction digits of every Instant")
    void analysisFixture() throws IOException {
        AiAnalysisEvent event = analysis(fixture("ai-analysis-event.json"));
        assertThat(event).isEqualTo(EXPECTED);
        assertThat(event.analyzedAt().getNano()).isEqualTo(123_456_789);
        assertThat(event.analyzedAt().toEpochMilli()).isEqualTo(1785406530123L);
    }

    @Test
    @DisplayName("lifecycle fixture is not an analysis message and is not converted")
    void lifecycleFixture() throws IOException {
        Message message = read(fixture("analysis-lifecycle-event.json"));
        assertThat(message).isEqualTo(new NonAnalysisMessage("LIFECYCLE_CHANGE"));
    }

    @Test
    @DisplayName("eventType null or absent is an analysis; any non-null value, known or not, is not")
    void discriminatorEdgeCases() throws IOException {
        String base = fixture("ai-analysis-event.json");
        assertThat(read(base.replace("{", "{\"eventType\":null,"))).isInstanceOf(AnalysisMessage.class);
        assertThat(read(base.replace("{", "{\"eventType\":\"SOMETHING_ELSE\",")))
                .isEqualTo(new NonAnalysisMessage("SOMETHING_ELSE"));
    }

    @Test
    @DisplayName("the analyzedAt encodings the consumer already accepted are still accepted, with exact value")
    void otherInstantEncodings() throws IOException {
        String base = fixture("ai-analysis-event.json");
        String numeric = "\"analyzedAt\":1785406530.123456789";
        assertThat(analysis(base.replace(numeric, "\"analyzedAt\":\"2026-07-30T10:15:30.123456789Z\"")).analyzedAt())
                .isEqualTo(ANALYZED_AT);
        assertThat(analysis(base.replace(numeric, "\"analyzedAt\":1785406530.123")).analyzedAt().toEpochMilli())
                .isEqualTo(1785406530123L);
        assertThat(analysis(base.replace(numeric, "\"analyzedAt\":1785406530")).analyzedAt())
                .isEqualTo(Instant.ofEpochSecond(1785406530L));
    }

    @Test
    @DisplayName("unknown properties are ignored, as in the current typed deserializer")
    void unknownPropertiesAreIgnored() throws IOException {
        String json = fixture("ai-analysis-event.json").replace("{", "{\"futureField\":{\"a\":1.5},");
        assertThat(analysis(json)).isEqualTo(EXPECTED);
    }

    @Test
    @DisplayName("a missing analyzedAt is NOT completed by the reader; the identity validation rejects it")
    void missingAnalyzedAtIsNotCompleted() throws IOException {
        String json = fixture("ai-analysis-event.json").replace("\"analyzedAt\":1785406530.123456789,", "");
        AiAnalysisEvent event = analysis(json);
        assertThat(event.analyzedAt()).isNull();
        assertThatThrownBy(() -> PersistableAnalysis.fromEvent(event)).isInstanceOf(InvalidAnalysisEventException.class);
    }

    @Test
    @DisplayName("S29 fixed case: analyzedAt 1785406530.123999999 gives epoch millis ...123 and the same id as the direct path; a double-based tree would give ...124")
    void boundaryCaseKeepsTheMillisecond() throws Exception {
        String boundary = fixture("ai-analysis-event.json")
                .replace("\"analyzedAt\":1785406530.123456789", "\"analyzedAt\":1785406530.123999999");

        AiAnalysisEvent viaReader = analysis(boundary);
        assertThat(viaReader.analyzedAt()).isEqualTo(Instant.parse("2026-07-30T10:15:30.123999999Z"));
        assertThat(viaReader.analyzedAt().toEpochMilli()).isEqualTo(1785406530123L);
        assertThat(AnalysisId.of(viaReader.podName(), viaReader.analyzedAt()).value())
                .isEqualTo("chaos-crashloop-pod-1785406530123");

        // The mapper that reads floats as double yields the other millisecond: this is what the reader avoids.
        ObjectMapper doubleMapper = JacksonUtils.enhancedObjectMapper();
        JsonNode lossyTree = doubleMapper.readTree(boundary);
        AiAnalysisEvent lossy = doubleMapper.treeToValue(lossyTree, AiAnalysisEvent.class);
        assertThat(lossy.analyzedAt().toEpochMilli()).isEqualTo(1785406530124L);
    }

    @Test
    @DisplayName("the reader uses one mapper with USE_BIG_DECIMAL_FOR_FLOATS to parse and to convert")
    void mapperIsExactAndShared() {
        assertThat(reader.mapper().isEnabled(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)).isTrue();
        assertThat(AnalysisMessageReader.newMapper().isEnabled(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)).isTrue();
        assertThat(reader.mapper()).isSameAs(reader.mapper());
    }

    @Test
    @DisplayName("the reader depends neither on the typed JsonDeserializer nor on any Kafka deserializer")
    void noDeserializerDependency() {
        noClasses().that().haveFullyQualifiedName(AnalysisMessageReader.class.getName())
                .should().dependOnClassesThat().resideInAPackage("org.springframework.kafka.support.serializer..")
                .check(new ClassFileImporter().importClasses(AnalysisMessageReader.class));
    }
}
