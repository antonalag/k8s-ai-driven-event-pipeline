package com.platform.analyzer.domain.service;

import com.platform.analyzer.domain.model.entity.AnalysisLifecycle;
import com.platform.analyzer.domain.model.enums.DismissalOutcome;
import com.platform.analyzer.domain.model.enums.HandoffEventKind;
import com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent;
import com.platform.analyzer.domain.model.valueobject.DismissalResult;
import com.platform.analyzer.domain.exception.AnalysisAlreadyResolvedException;
import com.platform.analyzer.domain.port.outbound.AnalysisLifecycleRepositoryPort;
import com.platform.analyzer.domain.exception.AnalysisNotFoundException;
import com.platform.analyzer.domain.port.inbound.DismissAnalysisUseCase;
import com.platform.analyzer.domain.port.outbound.DismissalMetricsPort;
import com.platform.analyzer.domain.port.outbound.LifecycleMessagingPort;
import com.platform.analyzer.domain.port.outbound.MessagingHandoffMetricsPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.time.LocalDateTime;

/**
 * Application-layer service implementing the dismiss analysis use case.
 * Coordinates lifecycle state transition, persistence, event publication,
 * and structured audit logging.
 *
 * <p>Each request is counted once ({@code pipeline.dismissals}): {@code dismissed}
 * as soon as {@code save} returns; {@code not_found} / {@code already_resolved} for the two business exceptions,
 * whether thrown by the read or by {@code save}; {@code error} for any other {@link RuntimeException} up to and
 * including {@code save}. A synchronous failure of the later {@code publishLifecycleEvent} is counted as a hand-off
 * failure ({@code lifecycle_change}), not as a failed dismissal; an asynchronous Kafka send failure is only logged and is neither propagated nor counted.
 * Every exception keeps propagating unchanged.
 */
public class DismissAnalysisService implements DismissAnalysisUseCase {

    private static final Logger log = LoggerFactory.getLogger(DismissAnalysisService.class);

    private final AnalysisLifecycleRepositoryPort lifecycleRepository;
    private final LifecycleMessagingPort messagingPort;
    private final DismissalMetricsPort dismissalMetrics;
    private final MessagingHandoffMetricsPort handoffMetrics;

    public DismissAnalysisService(AnalysisLifecycleRepositoryPort lifecycleRepository,
                                  LifecycleMessagingPort messagingPort,
                                  DismissalMetricsPort dismissalMetrics,
                                  MessagingHandoffMetricsPort handoffMetrics) {
        this.lifecycleRepository = lifecycleRepository;
        this.messagingPort = messagingPort;
        this.dismissalMetrics = dismissalMetrics;
        this.handoffMetrics = handoffMetrics;
    }

    @Override
    public DismissalResult dismiss(String analysisId, String reason) {
        AnalysisLifecycle lifecycle;
        try {
            lifecycle = lifecycleRepository.findById(analysisId)
                    .orElseThrow(() -> new AnalysisNotFoundException(analysisId));

            if (lifecycle.isResolved()) {
                throw new AnalysisAlreadyResolvedException(
                        analysisId, lifecycle.getStatus().name());
            }

            lifecycle.dismiss(reason, LocalDateTime.now());
            lifecycleRepository.save(lifecycle);
        } catch (AnalysisNotFoundException e) {
            dismissalMetrics.record(DismissalOutcome.NOT_FOUND);
            throw e;
        } catch (AnalysisAlreadyResolvedException e) {
            dismissalMetrics.record(DismissalOutcome.ALREADY_RESOLVED);
            throw e;
        } catch (RuntimeException e) {
            dismissalMetrics.record(DismissalOutcome.ERROR);
            throw e;
        }
        dismissalMetrics.record(DismissalOutcome.DISMISSED);

        AnalysisLifecycleEvent event = AnalysisLifecycleEvent.dismissed(lifecycle);
        try {
            messagingPort.publishLifecycleEvent(event);
        } catch (RuntimeException e) {
            handoffMetrics.failure(HandoffEventKind.LIFECYCLE_CHANGE);
            throw e;
        }

        log.info("[DISMISS] Analysis '{}' dismissed. Reason: '{}'",
                analysisId, lifecycle.getResolutionReason());

        return new DismissalResult(analysisId, lifecycle.getStatus());
    }
}
