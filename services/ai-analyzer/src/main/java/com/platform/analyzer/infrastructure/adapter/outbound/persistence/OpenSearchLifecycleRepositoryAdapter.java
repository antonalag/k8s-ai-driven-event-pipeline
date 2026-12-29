package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.exception.AnalysisAlreadyResolvedException;
import com.platform.analyzer.domain.exception.AnalysisNotFoundException;
import com.platform.analyzer.domain.exception.InvalidLifecycleEventException;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.entity.AnalysisLifecycle;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.LifecycleUpdateResult;
import com.platform.analyzer.domain.port.outbound.AnalysisLifecycleRepositoryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * Adapter implementing AnalysisLifecycleRepositoryPort using OpenSearch.
 * Activated when platform.storage.type=opensearch.
 * Legacy documents with null status are treated as PENDING.
 *
 * <p><b>Concurrency.</b> Every status write is a compare-and-set on the document version: the document is read
 * together with its {@code _seq_no}/{@code _primary_term} ({@code SeqNoPrimaryTerm} property), the transition is
 * decided on that read by the domain entity, and the write carries {@code if_seq_no}/{@code if_primary_term}, so
 * OpenSearch rejects it (HTTP 409, {@link OptimisticLockingFailureException}) if anything changed the document in
 * between. A rejected write is never repeated blindly: the document is re-read ONCE and the rules are re-evaluated
 * on the fresh state (a competing writer may have made the status terminal); a second conflict is thrown as a
 * transient failure. There is no delay and no other retry: any other failure makes exactly one write attempt.
 * Terminal statuses are never overwritten, and a missing document is never created.
 */
@Component
@ConditionalOnProperty(name = "platform.storage.type", havingValue = "opensearch")
public class OpenSearchLifecycleRepositoryAdapter implements AnalysisLifecycleRepositoryPort {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchLifecycleRepositoryAdapter.class);

    /** Evaluations of one operation: the first read plus one re-read after a version conflict. */
    private static final int MAX_EVALUATIONS = 2;

    private final SpringDataAiAnalysisRepository repository;

    public OpenSearchLifecycleRepositoryAdapter(SpringDataAiAnalysisRepository repository) {
        this.repository = repository;
    }

    @Override
    public Optional<AnalysisLifecycle> findById(String id) {
        return repository.findById(id)
            .map(this::toLifecycle);
    }

    @Override
    public void save(AnalysisLifecycle lifecycle) {
        String id = lifecycle.getId();
        for (int evaluation = 1; evaluation <= MAX_EVALUATIONS; evaluation++) {
            AiAnalysisDocument doc = read(id, "lifecycle-save");
            if (doc == null) {
                throw new AnalysisNotFoundException(id);
            }
            AnalysisStatus stored = statusOf(doc);
            if (stored.isTerminal()) {
                throw new AnalysisAlreadyResolvedException(id, stored.name());
            }
            doc.setStatus(lifecycle.getStatus().name());
            doc.setResolvedAt(lifecycle.getResolvedAt() == null ? null : lifecycle.getResolvedAt().toInstant(ZoneOffset.UTC));
            doc.setResolutionReason(lifecycle.getResolutionReason());
            if (write(doc, id, "lifecycle-save", evaluation)) {
                return;
            }
        }
        throw conflictPersisted(id, "lifecycle-save");
    }

    @Override
    public LifecycleUpdateResult updateStatus(String id, AnalysisStatus newStatus,
                                              Instant resolvedAt, String resolutionReason) {
        if (id == null || id.isBlank()) {
            throw new InvalidLifecycleEventException("analysisId must not be blank");
        }
        if (newStatus == null || !newStatus.isTerminal()) {
            throw new InvalidLifecycleEventException("newStatus must be DISMISSED or REMEDIATED: " + newStatus);
        }
        if (resolvedAt == null) {
            throw new InvalidLifecycleEventException("resolvedAt must not be null");
        }
        for (int evaluation = 1; evaluation <= MAX_EVALUATIONS; evaluation++) {
            AiAnalysisDocument doc = read(id, "updateStatus");
            if (doc == null) {
                log.warn("[LIFECYCLE-STORAGE] target not found analysisId={} newStatus={}", id, newStatus);
                return LifecycleUpdateResult.targetNotFound();
            }
            AnalysisLifecycle lifecycle = toLifecycle(doc);
            LifecycleUpdateOutcome outcome = lifecycle.transitionTo(
                    newStatus, LocalDateTime.ofInstant(resolvedAt, ZoneOffset.UTC), resolutionReason);
            if (outcome == LifecycleUpdateOutcome.REJECTED_TERMINAL) {
                log.warn("[LIFECYCLE-STORAGE] transition rejected, terminal status preserved analysisId={} stored={} requested={}",
                        id, lifecycle.getStatus(), newStatus);
            }
            if (outcome != LifecycleUpdateOutcome.APPLIED) {
                return new LifecycleUpdateResult(outcome, lifecycle.getStatus());
            }
            doc.setStatus(lifecycle.getStatus().name());
            doc.setResolvedAt(lifecycle.getResolvedAt().toInstant(ZoneOffset.UTC));
            doc.setResolutionReason(lifecycle.getResolutionReason());
            if (write(doc, id, "updateStatus", evaluation)) {
                return new LifecycleUpdateResult(LifecycleUpdateOutcome.APPLIED, newStatus);
            }
        }
        throw conflictPersisted(id, "updateStatus");
    }

    /** Reads the document with its version. Client failures are translated to typed persistence exceptions. */
    private AiAnalysisDocument read(String id, String operation) {
        try {
            return repository.findById(id).orElse(null);
        } catch (RuntimeException failure) {
            throw OpenSearchFailureTranslator.translate(operation + "/read", id, failure);
        }
    }

    /**
     * One conditional write attempt. Returns {@code true} when written; {@code false} on a version conflict
     * while a re-evaluation is still allowed; throws on a conflict that persists and on any other failure.
     */
    private boolean write(AiAnalysisDocument doc, String id, String operation, int evaluation) {
        if (doc.getSeqNoPrimaryTerm() == null) {
            // Never write unconditionally: a document read without its version would silently lose concurrent changes.
            throw new IllegalStateException("Document '" + id + "' was read without its version; refusing an unconditional write");
        }
        try {
            repository.save(doc);
            return true;
        } catch (OptimisticLockingFailureException conflict) {
            if (evaluation >= MAX_EVALUATIONS) {
                throw conflictPersisted(id, operation, conflict);
            }
            log.info("[LIFECYCLE-STORAGE] version conflict on analysisId={} during {}; re-reading once", id, operation);
            return false;
        } catch (RuntimeException failure) {
            throw OpenSearchFailureTranslator.translate(operation + "/write", id, failure);
        }
    }

    private static TransientPersistenceException conflictPersisted(String id, String operation) {
        return conflictPersisted(id, operation, null);
    }

    private static TransientPersistenceException conflictPersisted(String id, String operation, RuntimeException cause) {
        log.warn("[LIFECYCLE-STORAGE] version conflict persisted after re-evaluation analysisId={} operation={}", id, operation);
        return new TransientPersistenceException(
                "Version conflict persisted after one re-evaluation for '" + id + "' during " + operation, cause);
    }

    private AnalysisStatus statusOf(AiAnalysisDocument doc) {
        if (doc.getStatus() == null) {
            return AnalysisStatus.PENDING;
        }
        try {
            return AnalysisStatus.valueOf(doc.getStatus());
        } catch (IllegalArgumentException unknown) {
            throw new PermanentPersistenceException(
                    "Document '" + doc.getId() + "' has an unknown lifecycle status", unknown);
        }
    }

    private AnalysisLifecycle toLifecycle(AiAnalysisDocument doc) {
        AiAnalysis analysis = doc.toDomain();
        AnalysisStatus status = statusOf(doc);
        LocalDateTime resolvedAt = doc.getResolvedAt() != null
            ? LocalDateTime.ofInstant(doc.getResolvedAt(), ZoneOffset.UTC)
            : null;
        return new AnalysisLifecycle(
            doc.getId(), analysis, status, resolvedAt, doc.getResolutionReason());
    }
}
