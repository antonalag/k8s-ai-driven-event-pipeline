package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.platform.analyzer.domain.exception.InvalidLifecycleEventException;
import com.platform.analyzer.domain.exception.LifecycleTargetNotFoundException;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent;
import com.platform.analyzer.domain.model.valueobject.LifecycleUpdateResult;
import com.platform.analyzer.domain.port.outbound.AnalysisLifecycleRepositoryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Kafka consumer that updates the lifecycle status of analysis documents
 * upon receiving {@code LIFECYCLE_CHANGE} events on the {@code ai-analysis-events} topic.
 *
 * <p>Business results ({@code APPLIED}, {@code ALREADY_APPLIED}, {@code REJECTED_TERMINAL}) complete normally.
 * A missing target document is a transient failure ({@link LifecycleTargetNotFoundException}): on a replay the
 * lifecycle event can be processed before the document exists. An invalid event is a permanent failure. Nothing is
 * caught here: failures propagate to the listener container, whose error handler owns retry and dead-lettering.
 */
@Component
@ConditionalOnProperty(name = "platform.messaging.type", havingValue = "kafka")
public class AnalysisLifecycleConsumer {

    private static final Logger log = LoggerFactory.getLogger(AnalysisLifecycleConsumer.class);

    private final AnalysisLifecycleRepositoryPort repository;

    public AnalysisLifecycleConsumer(AnalysisLifecycleRepositoryPort repository) {
        this.repository = repository;
    }

    @KafkaListener(
            topics = "ai-analysis-events",
            groupId = "ai-lifecycle-group",
            properties = {
                    "spring.json.value.default.type=com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent",
                    "spring.json.use.type.headers=false"
            }
    )
    public void onLifecycleEvent(AnalysisLifecycleEvent event) {
        if (!"LIFECYCLE_CHANGE".equals(event.eventType())) {
            return;
        }
        AnalysisStatus target = validatedTarget(event);
        log.info("[LIFECYCLE-STORAGE] Received lifecycle event for analysis='{}' status='{}'",
                event.analysisId(), target);

        LifecycleUpdateResult result = repository.updateStatus(
                event.analysisId(), target, event.resolvedAt(), event.resolutionReason());

        switch (result.outcome()) {
            case APPLIED, ALREADY_APPLIED ->
                    log.info("[LIFECYCLE-STORAGE] analysis='{}' outcome={} status={}",
                            event.analysisId(), result.outcome(), result.currentStatus());
            case REJECTED_TERMINAL ->
                    log.info("[LIFECYCLE-STORAGE] analysis='{}' keeps terminal status {} (requested {})",
                            event.analysisId(), result.currentStatus(), target);
            case TARGET_NOT_FOUND -> {
                log.warn("[LIFECYCLE-STORAGE] analysis='{}' not found for status '{}'", event.analysisId(), target);
                throw new LifecycleTargetNotFoundException(event.analysisId(), target.name(), event.resolvedAt());
            }
        }
    }

    /** Validates the event before any I/O. */
    private static AnalysisStatus validatedTarget(AnalysisLifecycleEvent event) {
        if (event.analysisId() == null || event.analysisId().isBlank()) {
            throw new InvalidLifecycleEventException("analysisId must not be blank");
        }
        if (event.resolvedAt() == null) {
            throw new InvalidLifecycleEventException("resolvedAt must not be null (analysisId=" + event.analysisId() + ")");
        }
        AnalysisStatus target;
        try {
            target = event.newStatus() == null ? null : AnalysisStatus.valueOf(event.newStatus());
        } catch (IllegalArgumentException unknown) {
            throw new InvalidLifecycleEventException("Unknown newStatus (analysisId=" + event.analysisId() + ")");
        }
        if (target == null || !target.isTerminal()) {
            throw new InvalidLifecycleEventException(
                    "newStatus must be DISMISSED or REMEDIATED (analysisId=" + event.analysisId() + ")");
        }
        return target;
    }
}
