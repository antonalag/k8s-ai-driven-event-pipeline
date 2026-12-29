package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.exception.DocumentIdCollisionException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.IndexQuery;
import org.springframework.data.elasticsearch.core.query.IndexQueryBuilder;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Adapter implementing AiAnalysisRepositoryPort using OpenSearch.
 * Activated when platform.storage.type=opensearch.
 *
 * <p>Writes are create-only ({@code OpType.CREATE}) with a single attempt: no update, replace or delete of an existing
 * document, no sleeping and no retrying here (retry policy belongs to the message-consumption mechanism). A 409 on the
 * create is resolved by fetching the existing document: equal relevant fields are a duplicate (redelivery), different
 * ones are a collision. Failures are translated to Transient / Permanent exceptions and propagated.
 */
@Component
@ConditionalOnProperty(name = "platform.storage.type", havingValue = "opensearch")
public class OpenSearchAnalysisRepository implements AiAnalysisRepositoryPort {

    private static final Logger log = LoggerFactory.getLogger(OpenSearchAnalysisRepository.class);

    private final ElasticsearchOperations operations;
    private final SpringDataAiAnalysisRepository springDataRepository;

    public OpenSearchAnalysisRepository(ElasticsearchOperations operations,
                                        SpringDataAiAnalysisRepository springDataRepository) {
        this.operations = operations;
        this.springDataRepository = springDataRepository;
    }

    @Override
    public PersistenceOutcome saveIfAbsent(PersistableAnalysis analysis) {
        AiAnalysisDocument document = AiAnalysisDocument.from(analysis);
        String id = document.getId();
        IndexCoordinates index = operations.getIndexCoordinatesFor(AiAnalysisDocument.class);
        IndexQuery query = new IndexQueryBuilder()
                .withId(id)
                .withObject(document)
                .withOpType(IndexQuery.OpType.CREATE)
                .build();
        try {
            operations.index(query, index);
            log.info("[PERSISTENCE] created analysis document id={}", id);
            return PersistenceOutcome.CREATED;
        } catch (RuntimeException failure) {
            if (OpenSearchFailureClassifier.classify(failure).isConflict()) {
                return resolveConflict(analysis, id, index, failure);
            }
            throw OpenSearchFailureTranslator.translate("saveIfAbsent", id, failure);
        }
    }

    /** A 409 on CREATE: the document exists. Equal relevant fields are a duplicate, different ones a collision. */
    private PersistenceOutcome resolveConflict(PersistableAnalysis analysis, String id, IndexCoordinates index,
                                               RuntimeException conflict) {
        AiAnalysisDocument existing;
        try {
            existing = operations.get(id, AiAnalysisDocument.class, index);
        } catch (RuntimeException fetchFailure) {
            throw OpenSearchFailureTranslator.translate("saveIfAbsent/fetch-existing", id, fetchFailure);
        }
        if (existing == null) {
            log.warn("[PERSISTENCE] id={} conflicted on create but no document was found afterwards", id);
            throw new TransientPersistenceException(
                    "Document '" + id + "' conflicted on create but was not found afterwards", conflict);
        }
        List<String> differing = RelevantFields.differences(existing, analysis);
        if (differing.isEmpty()) {
            log.info("[PERSISTENCE] duplicate ignored id={} (redelivery, relevant fields equal)", id);
            return PersistenceOutcome.DUPLICATE_IGNORED;
        }
        log.error("[PERSISTENCE] id collision id={} podName={} differingFields={}",
                id, analysis.analysis().podName(), differing);
        throw new DocumentIdCollisionException(id, differing);
    }

    @Override
    public List<AiAnalysis> findByPodName(String podName) {
        try {
            return springDataRepository.findByPodNameOrderByAnalyzedAtDesc(podName)
                    .stream()
                    .map(AiAnalysisDocument::toDomain)
                    .toList();
        } catch (Exception e) {
            log.warn("OpenSearch query failed for pod '{}': {}. Returning empty history.",
                    podName, e.getMessage());
            return List.of();
        }
    }

    @Override
    public List<AiAnalysis> findByVerdict(String verdict) {
        try {
            return springDataRepository.findByVerdict(verdict)
                    .stream()
                    .map(AiAnalysisDocument::toDomain)
                    .toList();
        } catch (Exception e) {
            log.warn("OpenSearch query failed for verdict '{}': {}. Returning empty list.",
                    verdict, e.getMessage());
            return List.of();
        }
    }
}
