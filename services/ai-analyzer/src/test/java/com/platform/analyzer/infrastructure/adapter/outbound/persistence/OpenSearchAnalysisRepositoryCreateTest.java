package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.exception.DocumentIdCollisionException;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.PersistenceAccessDeniedException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.enums.PersistenceOutcome;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.opensearch.OpenSearchStatusException;
import org.opensearch.core.rest.RestStatus;
import org.springframework.data.elasticsearch.UncategorizedElasticsearchException;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.mapping.IndexCoordinates;
import org.springframework.data.elasticsearch.core.query.IndexQuery;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Task 3.5: create-only write, duplicate vs collision, single attempt (scenarios S1, S3 simulated, S4, S11, S18).
 * The mocked operations stand for OpenSearchRestTemplate; the real client structure is covered by
 * {@code OpenSearchClientErrorStubServerTest}, {@code OpenSearchAnalysisRepositoryClientFailureTest} and the integration tests.
 */
@DisplayName("OpenSearchAnalysisRepository.saveIfAbsent (task 3.5)")
class OpenSearchAnalysisRepositoryCreateTest {

    private static final IndexCoordinates INDEX = IndexCoordinates.of("ai-analysis-reports");
    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final Instant SOURCE_TS = Instant.parse("2026-07-30T10:15:29.500Z");

    private ElasticsearchOperations operations;
    private SpringDataAiAnalysisRepository springData;
    private OpenSearchAnalysisRepository repository;

    private static PersistableAnalysis persistable() {
        return PersistableAnalysis.fromEvent(new AiAnalysisEvent(
                "chaos-crashloop-pod", "chaos-validation", "CRITICAL_FAILURE", "root cause",
                List.of("kubectl get pods"), List.of("describe_pod", "get_events"), true, "llama3.1",
                ANALYZED_AT, SOURCE_TS));
    }

    private static RuntimeException statusFailure(RestStatus status) {
        return new UncategorizedElasticsearchException("client failure",
                new OpenSearchStatusException("status " + status, status));
    }

    @BeforeEach
    void setUp() {
        operations = mock(ElasticsearchOperations.class);
        springData = mock(SpringDataAiAnalysisRepository.class);
        when(operations.getIndexCoordinatesFor(AiAnalysisDocument.class)).thenReturn(INDEX);
        repository = new OpenSearchAnalysisRepository(operations, springData);
    }

    // ── create ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("creates with OpType.CREATE, the id and timestamps of the event, status PENDING; one write, nothing else")
    void createsWithOpTypeCreate() {
        when(operations.index(any(IndexQuery.class), eq(INDEX))).thenReturn("chaos-crashloop-pod-1785406530123");

        PersistenceOutcome outcome = repository.saveIfAbsent(persistable());

        assertThat(outcome).isEqualTo(PersistenceOutcome.CREATED);
        ArgumentCaptor<IndexQuery> captor = ArgumentCaptor.forClass(IndexQuery.class);
        verify(operations).index(captor.capture(), eq(INDEX));
        IndexQuery query = captor.getValue();
        assertThat(query.getOpType()).isEqualTo(IndexQuery.OpType.CREATE);
        assertThat(query.getId()).isEqualTo("chaos-crashloop-pod-1785406530123");
        AiAnalysisDocument document = (AiAnalysisDocument) query.getObject();
        assertThat(document.getId()).isEqualTo("chaos-crashloop-pod-1785406530123");
        assertThat(document.getAnalyzedAt()).isEqualTo(ANALYZED_AT);
        assertThat(document.getSourceEventTimestamp()).isEqualTo(SOURCE_TS);
        assertThat(document.getStatus()).isEqualTo("PENDING");
        verify(operations).getIndexCoordinatesFor(AiAnalysisDocument.class);
        verifyNoMoreInteractions(operations);          // no get, save, update, delete, bulk
        verifyNoInteractions(springData);
    }

    // ── duplicate (redelivery) ────────────────────────────────────────────────

    @Test
    @DisplayName("S1: the same event again -> 409 -> existing document equal -> DUPLICATE_IGNORED, nothing is written besides the CREATE attempt")
    void redeliveryIsADuplicate() {
        PersistableAnalysis analysis = persistable();
        when(operations.index(any(IndexQuery.class), eq(INDEX))).thenReturn("id").thenThrow(statusFailure(RestStatus.CONFLICT));
        when(operations.get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX))).thenReturn(AiAnalysisDocument.from(analysis));

        assertThat(repository.saveIfAbsent(analysis)).isEqualTo(PersistenceOutcome.CREATED);
        assertThat(repository.saveIfAbsent(analysis)).isEqualTo(PersistenceOutcome.DUPLICATE_IGNORED);

        verify(operations, times(2)).index(any(IndexQuery.class), eq(INDEX));   // two CREATE attempts, never a replace
        verify(operations).get("chaos-crashloop-pod-1785406530123", AiAnalysisDocument.class, INDEX);
        verify(operations, times(2)).getIndexCoordinatesFor(AiAnalysisDocument.class);
        verifyNoMoreInteractions(operations);
    }

    @Test
    @DisplayName("S11: an already DISMISSED document is still a duplicate of its original event and is not touched")
    void dismissedDocumentIsStillADuplicate() {
        PersistableAnalysis analysis = persistable();
        AiAnalysisDocument stored = AiAnalysisDocument.from(analysis);
        stored.setStatus("DISMISSED");
        stored.setResolvedAt(Instant.parse("2026-07-30T10:20:00.250Z"));
        stored.setResolutionReason("operator dismissed");
        when(operations.index(any(IndexQuery.class), eq(INDEX))).thenThrow(statusFailure(RestStatus.CONFLICT));
        when(operations.get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX))).thenReturn(stored);

        assertThat(repository.saveIfAbsent(analysis)).isEqualTo(PersistenceOutcome.DUPLICATE_IGNORED);

        assertThat(stored.getStatus()).isEqualTo("DISMISSED");
        assertThat(stored.getResolutionReason()).isEqualTo("operator dismissed");
        verify(operations, times(1)).index(any(IndexQuery.class), eq(INDEX));
        verify(operations).get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX));
        verify(operations).getIndexCoordinatesFor(AiAnalysisDocument.class);
        verifyNoMoreInteractions(operations);
    }

    @Test
    @DisplayName("a document stored with millisecond precision, or written before normalization (null lists, no model), is a duplicate")
    void storedSideIsNormalizedAndComparedAtMillisecondPrecision() {
        PersistableAnalysis analysis = persistable();
        AiAnalysisDocument stored = AiAnalysisDocument.from(analysis);
        ReflectionTestUtils.setField(stored, "analyzedAt", Instant.parse("2026-07-30T10:15:30.123Z"));
        ReflectionTestUtils.setField(stored, "sourceEventTimestamp", SOURCE_TS);
        when(operations.index(any(IndexQuery.class), eq(INDEX))).thenThrow(statusFailure(RestStatus.CONFLICT));
        when(operations.get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX))).thenReturn(stored);
        assertThat(repository.saveIfAbsent(analysis)).isEqualTo(PersistenceOutcome.DUPLICATE_IGNORED);

        PersistableAnalysis sparse = PersistableAnalysis.fromEvent(new AiAnalysisEvent(
                "chaos-crashloop-pod", "chaos-validation", "CRITICAL_FAILURE", "root cause", null, null, false, null,
                ANALYZED_AT, null));
        AiAnalysisDocument legacy = AiAnalysisDocument.from(sparse);
        ReflectionTestUtils.setField(legacy, "recommendedActions", null);
        ReflectionTestUtils.setField(legacy, "mcpToolsUsed", null);
        ReflectionTestUtils.setField(legacy, "modelUsed", null);
        when(operations.get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX))).thenReturn(legacy);
        assertThat(repository.saveIfAbsent(sparse)).isEqualTo(PersistenceOutcome.DUPLICATE_IGNORED);
    }

    // ── collision ─────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "S4: stored {0} differs -> collision naming it, stored document untouched")
    @ValueSource(strings = {"verdict", "namespace", "rootCauseAnalysis", "recommendedActions", "mcpToolsUsed",
            "mcpContextAvailable", "modelUsed", "sourceEventTimestamp"})
    void differentContentIsACollision(String field) {
        PersistableAnalysis analysis = persistable();
        AiAnalysisDocument stored = AiAnalysisDocument.from(analysis);
        switch (field) {
            case "verdict" -> ReflectionTestUtils.setField(stored, "verdict", "HEALTHY");
            case "namespace" -> ReflectionTestUtils.setField(stored, "namespace", "other");
            case "rootCauseAnalysis" -> ReflectionTestUtils.setField(stored, "rootCauseAnalysis", "different");
            case "recommendedActions" -> ReflectionTestUtils.setField(stored, "recommendedActions", List.of("other"));
            case "mcpToolsUsed" -> ReflectionTestUtils.setField(stored, "mcpToolsUsed", List.of("get_logs"));
            case "mcpContextAvailable" -> ReflectionTestUtils.setField(stored, "mcpContextAvailable", false);
            case "modelUsed" -> ReflectionTestUtils.setField(stored, "modelUsed", "other-model");
            case "sourceEventTimestamp" -> ReflectionTestUtils.setField(stored, "sourceEventTimestamp", SOURCE_TS.plusMillis(1));
            default -> throw new IllegalStateException(field);
        }
        when(operations.index(any(IndexQuery.class), eq(INDEX))).thenThrow(statusFailure(RestStatus.CONFLICT));
        when(operations.get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX))).thenReturn(stored);

        assertThatThrownBy(() -> repository.saveIfAbsent(analysis))
                .isInstanceOfSatisfying(DocumentIdCollisionException.class, e -> {
                    assertThat(e.getDocumentId()).isEqualTo("chaos-crashloop-pod-1785406530123");
                    assertThat(e.getDifferingFields()).containsExactly(field);
                    assertThat(e.getMessage()).doesNotContain("different").doesNotContain("other-model");
                })
                .isInstanceOf(PermanentPersistenceException.class);
        verify(operations, times(1)).index(any(IndexQuery.class), eq(INDEX));
        verify(operations).get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX));
        verify(operations).getIndexCoordinatesFor(AiAnalysisDocument.class);
        verifyNoMoreInteractions(operations);          // the stored document is never replaced
    }

    @Test
    @DisplayName("409 but the document is gone afterwards -> transient, nothing is written")
    void conflictThenMissingIsTransient() {
        when(operations.index(any(IndexQuery.class), eq(INDEX))).thenThrow(statusFailure(RestStatus.CONFLICT));
        when(operations.get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX))).thenReturn(null);

        assertThatThrownBy(() -> repository.saveIfAbsent(persistable())).isInstanceOf(TransientPersistenceException.class);
        verify(operations, times(1)).index(any(IndexQuery.class), eq(INDEX));
    }

    @Test
    @DisplayName("409 and the fetch fails: the fetch failure is classified (503 transient, 401 access denied)")
    void fetchFailureIsClassified() {
        when(operations.index(any(IndexQuery.class), eq(INDEX))).thenThrow(statusFailure(RestStatus.CONFLICT));
        when(operations.get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX)))
                .thenThrow(statusFailure(RestStatus.SERVICE_UNAVAILABLE))
                .thenThrow(statusFailure(RestStatus.UNAUTHORIZED));

        assertThatThrownBy(() -> repository.saveIfAbsent(persistable())).isInstanceOf(TransientPersistenceException.class);
        assertThatThrownBy(() -> repository.saveIfAbsent(persistable())).isInstanceOf(PersistenceAccessDeniedException.class);
    }

    // ── failures: one attempt, typed, original cause kept (S15, S18) ───────────

    @Test
    @DisplayName("S18: a failure makes exactly one write attempt, no sleeping, and is propagated typed with its cause")
    void failuresAreSingleAttemptAndPropagated() {
        record Case(RuntimeException failure, Class<? extends RuntimeException> expected) { }
        List<Case> cases = List.of(
                new Case(statusFailure(RestStatus.SERVICE_UNAVAILABLE), TransientPersistenceException.class),
                new Case(statusFailure(RestStatus.TOO_MANY_REQUESTS), TransientPersistenceException.class),
                new Case(statusFailure(RestStatus.BAD_GATEWAY), TransientPersistenceException.class),
                new Case(new org.springframework.dao.DataAccessResourceFailureException("down"), TransientPersistenceException.class),
                new Case(new IllegalStateException("anything unclassified"), TransientPersistenceException.class),
                new Case(statusFailure(RestStatus.UNAUTHORIZED), PersistenceAccessDeniedException.class),
                new Case(statusFailure(RestStatus.FORBIDDEN), PersistenceAccessDeniedException.class),
                new Case(statusFailure(RestStatus.BAD_REQUEST), PermanentPersistenceException.class),
                new Case(statusFailure(RestStatus.REQUEST_ENTITY_TOO_LARGE), PermanentPersistenceException.class));
        long start = System.nanoTime();
        for (Case c : cases) {
            ElasticsearchOperations ops = mock(ElasticsearchOperations.class);
            when(ops.getIndexCoordinatesFor(AiAnalysisDocument.class)).thenReturn(INDEX);
            when(ops.index(any(IndexQuery.class), eq(INDEX))).thenThrow(c.failure());
            OpenSearchAnalysisRepository repo = new OpenSearchAnalysisRepository(ops, springData);

            assertThatThrownBy(() -> repo.saveIfAbsent(persistable()))
                    .as(c.failure().toString())
                    .isInstanceOf(c.expected())
                    .hasCause(c.failure());
            verify(ops, times(1)).index(any(IndexQuery.class), eq(INDEX));
            verify(ops, times(0)).get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX));
        }
        assertThat((System.nanoTime() - start) / 1_000_000).as("no waiting between or inside attempts").isLessThan(2_000);
    }

    @Test
    @DisplayName("H-15: the client translation failure is transient, keeps the NullPointerException as cause and does not try to fetch")
    void clientTranslationFailure() {
        NullPointerException npe = new NullPointerException("status() is null");
        npe.setStackTrace(new StackTraceElement[]{new StackTraceElement(
                OpenSearchFailureClassifier.CLIENT_TRANSLATOR_CLASS, "isSeqNoConflict", "OpenSearchExceptionTranslator.java", 121)});
        when(operations.index(any(IndexQuery.class), eq(INDEX))).thenThrow(npe);

        assertThatThrownBy(() -> repository.saveIfAbsent(persistable()))
                .isInstanceOf(TransientPersistenceException.class)
                .hasCause(npe);
        verify(operations, times(1)).index(any(IndexQuery.class), eq(INDEX));
        verify(operations, times(0)).get(anyString(), eq(AiAnalysisDocument.class), eq(INDEX));
    }

    @Test
    @DisplayName("any other NullPointerException is not the H-15 failure: it is unclassified-transient without the dedicated diagnostics")
    void otherNullPointerExceptionIsNotTheClientTranslationFailure() {
        try (var logs = new com.platform.analyzer.infrastructure.integration.LogCapture(OpenSearchFailureTranslator.class)) {
            when(operations.index(any(IndexQuery.class), eq(INDEX))).thenThrow(new NullPointerException("application bug"));
            assertThatThrownBy(() -> repository.saveIfAbsent(persistable())).isInstanceOf(TransientPersistenceException.class);
            assertThat(logs.events()).noneMatch(e -> e.getFormattedMessage().contains("opensearch_client_translation_failure"));
        }
    }
}
