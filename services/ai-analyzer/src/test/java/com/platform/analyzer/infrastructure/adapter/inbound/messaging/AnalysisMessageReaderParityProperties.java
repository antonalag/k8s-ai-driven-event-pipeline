package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.AnalysisId;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisMessageReader.AnalysisMessage;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Property S29 (task 4.1a, requirement 5.9): for the same analysis payload, the {@code Instant}, the epoch
 * milliseconds and the {@link AnalysisId} obtained through the direct path (the typed {@code JsonDeserializer}
 * configured like the listener, used as the reference) and through {@link AnalysisMessageReader} are identical,
 * including values whose nanoseconds round differently as a {@code double}.
 * Payloads are produced by the real Spring Kafka {@code JsonSerializer}.
 */
class AnalysisMessageReaderParityProperties {

    private static final JsonSerializer<Object> SERIALIZER = serializer();
    private static final JsonDeserializer<AiAnalysisEvent> DIRECT = direct();
    private static final AnalysisMessageReader READER = new AnalysisMessageReader();

    private static JsonSerializer<Object> serializer() {
        JsonSerializer<Object> s = new JsonSerializer<>();
        s.configure(Map.of("spring.json.add.type.headers", true), false);
        return s;
    }

    private static JsonDeserializer<AiAnalysisEvent> direct() {
        JsonDeserializer<AiAnalysisEvent> d = new JsonDeserializer<>();
        d.configure(Map.of(
                "spring.json.value.default.type", AiAnalysisEvent.class.getName(),
                "spring.json.use.type.headers", false,
                "spring.json.trusted.packages", "*"), false);
        return d;
    }

    /** Instants anywhere in 2000-2100, with arbitrary nanoseconds or within 1 microsecond of a millisecond edge. */
    @Provide
    Arbitrary<Instant> instants() {
        Arbitrary<Long> seconds = Arbitraries.longs().between(946_684_800L, 4_102_444_800L);
        Arbitrary<Integer> anyNanos = Arbitraries.integers().between(0, 999_999_999);
        Arbitrary<Integer> nearEdge = Combinators.combine(
                        Arbitraries.integers().between(0, 999),        // millisecond within the second
                        Arbitraries.integers().between(-1000, 1000))   // distance to the edge, in nanoseconds
                .as((milli, delta) -> Math.max(0, Math.min(999_999_999, milli * 1_000_000 + delta)));
        Arbitrary<Integer> topOfSecond = Arbitraries.of(0, 1, 999, 999_000, 999_999, 999_999_000, 999_999_999);
        return Combinators.combine(seconds, Arbitraries.oneOf(anyNanos, nearEdge, topOfSecond))
                .as(Instant::ofEpochSecond);
    }

    private static AiAnalysisEvent event(Instant analyzedAt, Instant sourceTs) {
        return new AiAnalysisEvent("chaos-crashloop-pod", "chaos-validation", "CRITICAL_FAILURE", "root cause",
                List.of("kubectl get pods"), List.of("describe_pod"), true, "llama3.1", analyzedAt, sourceTs);
    }

    @Property(tries = 2000)
    void readerAndDirectPathAgreeOnInstantMillisAndId(
            @ForAll("instants") Instant analyzedAt, @ForAll("instants") Instant sourceTs) {
        byte[] payload = SERIALIZER.serialize("ai-analysis-events", new RecordHeaders(), event(analyzedAt, sourceTs));

        AiAnalysisEvent direct = DIRECT.deserialize("ai-analysis-events", new RecordHeaders(), payload);
        AiAnalysisEvent viaReader = ((AnalysisMessage) READER.read(payload)).event();

        assertThat(viaReader.analyzedAt()).isEqualTo(direct.analyzedAt()).isEqualTo(analyzedAt);
        assertThat(viaReader.sourceEventTimestamp()).isEqualTo(direct.sourceEventTimestamp()).isEqualTo(sourceTs);
        assertThat(viaReader.analyzedAt().toEpochMilli()).isEqualTo(direct.analyzedAt().toEpochMilli());
        assertThat(AnalysisId.of(viaReader.podName(), viaReader.analyzedAt()))
                .isEqualTo(AnalysisId.of(direct.podName(), direct.analyzedAt()));
        assertThat(viaReader).isEqualTo(direct);
    }
}
