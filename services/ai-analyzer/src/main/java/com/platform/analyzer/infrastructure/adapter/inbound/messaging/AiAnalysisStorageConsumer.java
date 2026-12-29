package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisMessageReader.AnalysisMessage;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisMessageReader.Message;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisMessageReader.NonAnalysisMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Kafka consumer that persists analysis events into the storage layer.
 *
 * <p>The payload arrives as the original bytes ({@code ByteArrayDeserializer}, a per-listener override of the
 * global JSON consumer settings) and is read by {@link AnalysisMessageReader}, which keeps the nine fractional
 * digits of every {@code Instant}; the document identifier is therefore derived from exactly the
 * {@code analyzedAt} the producer wrote. The topic is shared with lifecycle events: any message that carries a
 * non-null {@code eventType} is skipped.
 *
 * <p>Persistence failures are NOT caught here: they propagate to the listener container, whose error handler
 * owns retry and dead-letter behavior.
 */
@Component
@ConditionalOnProperty(name = "platform.messaging.type", havingValue = "kafka")
public class AiAnalysisStorageConsumer {

    private static final Logger log = LoggerFactory.getLogger(AiAnalysisStorageConsumer.class);

    private final AiAnalysisRepositoryPort repositoryPort;
    private final AnalysisMessageReader reader = new AnalysisMessageReader();

    public AiAnalysisStorageConsumer(AiAnalysisRepositoryPort repositoryPort) {
        this.repositoryPort = repositoryPort;
    }

    @KafkaListener(
            topics = "ai-analysis-events",
            groupId = "ai-storage-group",
            properties = "value.deserializer=org.apache.kafka.common.serialization.ByteArrayDeserializer"
    )
    public void onAnalysisEvent(byte[] payload) {
        Message message = reader.read(payload);
        if (message instanceof NonAnalysisMessage skipped) {
            log.debug("[STORAGE] Skipping non-analysis message (eventType='{}')", skipped.eventType());
            return;
        }
        PersistableAnalysis persistable = PersistableAnalysis.fromEvent(((AnalysisMessage) message).event());
        log.info("[STORAGE] Received analysis event id='{}' verdict='{}'",
                persistable.id(), persistable.analysis().verdict());
        PersistenceOutcome outcome = repositoryPort.saveIfAbsent(persistable);
        log.info("[STORAGE] Analysis id='{}' outcome={}", persistable.id(), outcome);
    }
}
