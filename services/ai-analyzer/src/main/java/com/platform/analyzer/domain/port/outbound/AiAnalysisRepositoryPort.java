package com.platform.analyzer.domain.port.outbound;

import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;

import java.util.List;

/**
 * Port for persisting and querying AI analyses.
 * Implementations (OpenSearch, PostgreSQL, etc.) reside in infrastructure/.
 */
public interface AiAnalysisRepositoryPort {

    /**
     * Creates the document of {@code analysis} if and only if none exists under its identifier; it never
     * updates, replaces or deletes an existing document and performs a single write attempt.
     *
     * @return {@code CREATED}, or {@code DUPLICATE_IGNORED} when a document with equal relevant fields
     *         already exists (a redelivery)
     * @throws com.platform.analyzer.domain.exception.DocumentIdCollisionException if a document with the same
     *         identifier but different content exists (permanent)
     * @throws com.platform.analyzer.domain.exception.TransientPersistenceException when repeating may succeed
     * @throws com.platform.analyzer.domain.exception.PermanentPersistenceException when repeating cannot succeed
     */
    PersistenceOutcome saveIfAbsent(PersistableAnalysis analysis);

    List<AiAnalysis> findByPodName(String podName);

    List<AiAnalysis> findByVerdict(String verdict);
}
