package com.platform.analyzer.domain.service;

import com.platform.analyzer.domain.exception.DocumentIdCollisionException;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.model.enums.FailureClass;
import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.domain.model.command.FixImageCommand;
import com.platform.analyzer.domain.model.valueobject.RemediationResult;
import com.platform.analyzer.domain.model.command.RestartCommand;
import com.platform.analyzer.domain.model.command.ScaleCommand;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import com.platform.analyzer.domain.port.outbound.RemediationPort;
import com.platform.analyzer.domain.port.outbound.RemediationVerdictMetricsPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Application-layer orchestrator for remediation requests.
 * Coordinates command construction, port dispatch, and structured audit logging.
 * On successful remediation, persists a HEALTHY verdict to close the diagnostic loop.
 */
public class RemediationOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(RemediationOrchestrator.class);

    private final RemediationPort remediationPort;
    private final AiAnalysisRepositoryPort analysisRepository;
    private final Clock clock;
    private final RemediationVerdictMetricsPort verdictMetrics;

    public RemediationOrchestrator(RemediationPort remediationPort,
                                   AiAnalysisRepositoryPort analysisRepository,
                                   Clock clock,
                                   RemediationVerdictMetricsPort verdictMetrics) {
        this.remediationPort = remediationPort;
        this.analysisRepository = analysisRepository;
        this.clock = clock;
        this.verdictMetrics = verdictMetrics;
    }

    /**
     * Executes a remediation action via the port.
     *
     * @param action the tool name (restart_deployment, scale_deployment, fix_container_image)
     * @param correlationId UUID linking to the original AiAnalysis failure
     * @param deploymentName target deployment
     * @param namespace target namespace
     * @param replicas desired replicas (nullable, only for scale_deployment)
     * @param containerName container to patch (nullable, only for fix_container_image)
     * @param correctImage image to apply (nullable, only for fix_container_image)
     * @return RemediationResult (Success or Failure)
     */
    public RemediationResult execute(String action,
                                     UUID correlationId,
                                     String deploymentName,
                                     String namespace,
                                     Integer replicas,
                                     String containerName,
                                     String correctImage) {

        long startTime = System.currentTimeMillis();

        RemediationResult result = dispatch(action, correlationId, deploymentName, namespace,
                replicas, containerName, correctImage);

        long durationMs = System.currentTimeMillis() - startTime;

        if (result instanceof RemediationResult.Success) {
            logSuccess(correlationId, action, deploymentName, namespace, durationMs);
            persistHealthyVerdict(correlationId, deploymentName, namespace, action);
        } else if (result instanceof RemediationResult.Failure failure) {
            logFailure(correlationId, action, failure.errorCode(), failure.errorMessage(), durationMs);
        }

        return result;
    }

    /**
     * Routes the request to the appropriate RemediationPort method based on action name.
     */
    private RemediationResult dispatch(String action,
                                       UUID correlationId,
                                       String deploymentName,
                                       String namespace,
                                       Integer replicas,
                                       String containerName,
                                       String correctImage) {
        return switch (action) {
            case "restart_deployment" -> remediationPort.restartDeployment(
                    new RestartCommand(correlationId, deploymentName, namespace));

            case "scale_deployment" -> {
                if (replicas == null) {
                    yield new RemediationResult.Failure(action, "INVALID_PARAMS",
                            "replicas is required for scale_deployment", Instant.now());
                }
                yield remediationPort.scaleDeployment(
                        new ScaleCommand(correlationId, deploymentName, namespace, replicas));
            }

            case "fix_container_image" -> {
                if (containerName == null || containerName.isBlank()) {
                    yield new RemediationResult.Failure(action, "INVALID_PARAMS",
                            "containerName is required for fix_container_image", Instant.now());
                }
                if (correctImage == null || correctImage.isBlank()) {
                    yield new RemediationResult.Failure(action, "INVALID_PARAMS",
                            "correctImage is required for fix_container_image", Instant.now());
                }
                yield remediationPort.fixContainerImage(
                        new FixImageCommand(correlationId, deploymentName, namespace, containerName, correctImage));
            }

            default -> new RemediationResult.Failure(action, "UNSUPPORTED_ACTION",
                    "Action '" + action + "' is not a supported remediation action", Instant.now());
        };
    }

    private void logSuccess(UUID correlationId, String action, String deployment, String namespace, long durationMs) {
        log.info("""
                {"event":"remediation_executed","correlationId":"{}","action":"{}","deployment":"{}","namespace":"{}","status":"success","durationMs":{}}""",
                correlationId, action, deployment, namespace, durationMs);
    }

    private void logFailure(UUID correlationId, String action, String errorCode, String errorMessage, long durationMs) {
        log.warn("""
                {"event":"remediation_failed","correlationId":"{}","action":"{}","errorCode":"{}","errorMessage":"{}","durationMs":{}}""",
                correlationId, action, errorCode, errorMessage, durationMs);
    }

    /**
     * Persists a HEALTHY verdict for the deployment after successful remediation (create-only).
     * Uses the deploymentName as a synthetic podName prefix that the query controller
     * groups with the original pod analyses via extractDeploymentPrefix.
     *
     * <p>The remediation has already succeeded, so a persistence failure never changes its result. It is also never
     * silent: it is logged as a structured ERROR event and counted. There is NO automatic recovery on this route
     * (no retry, no Kafka publication, no outbox): when the write fails the HEALTHY document is not created.
     * The identity instant comes from the injected clock, read once.
     */
    private void persistHealthyVerdict(UUID correlationId, String deploymentName, String namespace, String action) {
        String analysisId = null;
        try {
            // Synthetic podName following K8s naming: deployment-remediated-resolved
            String syntheticPodName = deploymentName + "-remediated-resolved";
            AiAnalysis healthy = new AiAnalysis(
                    syntheticPodName,
                    namespace,
                    "HEALTHY",
                    "Remediated via " + action + ". Pod recovered.",
                    List.of()
            );
            PersistableAnalysis persistable = PersistableAnalysis.local(healthy, clock.instant());
            analysisId = persistable.id().value();
            PersistenceOutcome outcome = analysisRepository.saveIfAbsent(persistable);
            log.info("[REMEDIATION] HEALTHY verdict for deployment '{}': {} (id '{}')",
                    deploymentName, outcome, analysisId);
        } catch (RuntimeException e) {
            FailureClass failureClass = failureClassOf(e);
            log.error("""
                    {"event":"healthy_verdict_persistence_failed","correlationId":"{}","action":"{}","deployment":"{}","namespace":"{}","analysisId":"{}","failureClass":"{}","autoRecovery":"none","exception":"{}"}""",
                    correlationId, action, deploymentName, namespace,
                    analysisId == null ? "" : analysisId,
                    failureClass.name().toLowerCase(Locale.ROOT), e.getClass().getSimpleName());
            verdictMetrics.recordHealthyVerdictPersistenceFailure(failureClass);
        }
    }

    private static FailureClass failureClassOf(RuntimeException e) {
        if (e instanceof DocumentIdCollisionException) {
            return FailureClass.COLLISION;
        }
        if (e instanceof PermanentPersistenceException) {
            return FailureClass.PERMANENT;
        }
        return FailureClass.TRANSIENT;
    }
}
