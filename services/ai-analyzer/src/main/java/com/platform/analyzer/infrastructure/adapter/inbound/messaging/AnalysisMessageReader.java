package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import org.springframework.kafka.support.JacksonUtils;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Reads the original bytes of a message of the {@code ai-analysis-events} topic and tells analysis events
 * from other messages (lifecycle events) by the payload alone.
 *
 * <p><b>Exactness.</b> The payload is parsed with an {@link ObjectMapper} that reads floating point numbers
 * as {@code BigDecimal} ({@link DeserializationFeature#USE_BIG_DECIMAL_FOR_FLOATS}). The same mapper converts
 * the tree to {@link AiAnalysisEvent}. No decimal is converted to {@code double} anywhere on this path, so the
 * nine fractional digits that the producer writes for an {@code Instant} are preserved. This matters because the
 * document identifier contains the epoch milliseconds of {@code analyzedAt}: through a double-based tree the
 * value {@code 1785406530.123999999} would give {@code ...124} instead of {@code ...123}.
 * The mapper is otherwise Spring Kafka's own default (well-known modules such as {@code JavaTimeModule},
 * unknown properties ignored), so it reads what the producer wrote exactly as the typed
 * {@code JsonDeserializer} does.
 *
 * <p><b>Discrimination.</b> A JSON object with a non-null {@code eventType} is not an analysis event. Everything
 * else is converted to {@link AiAnalysisEvent}. No timestamp is completed and nothing is validated here:
 * identity validation belongs to {@code PersistableAnalysis}.
 *
 * <p>The behavior for payloads that are not a JSON object, or that cannot be parsed, is not defined by this
 * class (it belongs to the Kafka reliability work): parsing problems surface as {@link UncheckedIOException}.
 *
 * <p>Not wired into any listener yet.
 */
public final class AnalysisMessageReader {

    /** Result of reading one message. */
    public sealed interface Message permits AnalysisMessage, NonAnalysisMessage {
    }

    /** An analysis event, exactly as written by the producer (possibly invalid; see {@code PersistableAnalysis}). */
    public record AnalysisMessage(AiAnalysisEvent event) implements Message {
    }

    /** Any message that carries a non-null {@code eventType}; the storage path skips it. */
    public record NonAnalysisMessage(String eventType) implements Message {
    }

    private static final String EVENT_TYPE = "eventType";

    private final ObjectMapper mapper = newMapper();

    /** The exact-decimal mapper used for parsing and for the conversion. Visible for tests. */
    static ObjectMapper newMapper() {
        return JacksonUtils.enhancedObjectMapper()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    ObjectMapper mapper() {
        return mapper;
    }

    public Message read(byte[] payload) {
        try {
            JsonNode tree = mapper.readTree(payload);
            if (tree != null && tree.hasNonNull(EVENT_TYPE)) {
                return new NonAnalysisMessage(tree.get(EVENT_TYPE).asText());
            }
            return new AnalysisMessage(mapper.treeToValue(tree, AiAnalysisEvent.class));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
