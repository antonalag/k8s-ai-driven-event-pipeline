package com.platform.analyzer.domain.port.outbound;

import com.platform.analyzer.domain.model.entity.AnalysisLifecycle;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.valueobject.LifecycleUpdateResult;

import java.time.Instant;
import java.util.Optional;

/**
 * Outbound port for persistence operations on the {@link AnalysisLifecycle} aggregate.
 */
public interface AnalysisLifecycleRepositoryPort {

    Optional<AnalysisLifecycle> findById(String id);

    /**
     * Persists the lifecycle fields (status, resolvedAt, resolution reason) of an existing analysis. The write is
     * conditional on the version of the document that was evaluated, so it can neither overwrite a concurrent change
     * nor change a terminal status.
     *
     * @throws com.platform.analyzer.domain.exception.AnalysisNotFoundException if the document does not exist
     *         (nothing is created)
     * @throws com.platform.analyzer.domain.exception.AnalysisAlreadyResolvedException if the stored status is
     *         already terminal (nothing is written)
     * @throws com.platform.analyzer.domain.exception.TransientPersistenceException if the store could not be
     *         written, including a version conflict that persisted after one re-evaluation
     */
    void save(AnalysisLifecycle lifecycle);

    /**
     * Applies a lifecycle event to a persisted analysis: moves it from PENDING to a terminal status. Business results
     * are returned, not thrown:
     * <ul>
     *   <li>{@code APPLIED}: the status changed;</li>
     *   <li>{@code ALREADY_APPLIED}: it already had {@code newStatus}; nothing was written;</li>
     *   <li>{@code REJECTED_TERMINAL}: it has the other terminal status, which is preserved; nothing was written;</li>
     *   <li>{@code TARGET_NOT_FOUND}: no document exists; nothing was created.</li>
     * </ul>
     * The write is conditional on the version evaluated; on a version conflict the document is re-read once and the
     * rules are re-evaluated. A second conflict, or any other failure, is thrown as a typed persistence exception.
     *
     * @param newStatus a terminal status
     * @throws com.platform.analyzer.domain.exception.InvalidLifecycleEventException if an argument is invalid
     *         (no I/O is performed)
     */
    LifecycleUpdateResult updateStatus(String id, AnalysisStatus newStatus, Instant resolvedAt, String resolutionReason);
}
