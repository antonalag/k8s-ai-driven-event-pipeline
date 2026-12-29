package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.exception.AnalysisAlreadyResolvedException;
import com.platform.analyzer.domain.exception.AnalysisNotFoundException;
import com.platform.analyzer.domain.exception.InvalidLifecycleEventException;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.PersistenceAccessDeniedException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.entity.AnalysisLifecycle;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.LifecycleUpdateResult;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.opensearch.OpenSearchStatusException;
import org.opensearch.core.rest.RestStatus;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.elasticsearch.UncategorizedElasticsearchException;
import org.springframework.data.elasticsearch.core.query.SeqNoPrimaryTerm;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Tasks 4.3–4.4 (unit level): decision logic and exact counts of reads and writes in every branch, including the
 * failures that must NOT trigger a re-read. The behavior against the real server (real version conflicts, real
 * concurrency) is in {@code OpenSearchLifecycleRepositoryAdapterIT}.
 */
@DisplayName("OpenSearchLifecycleRepositoryAdapter (unit)")
class OpenSearchLifecycleRepositoryAdapterTest {

    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final Instant T1 = Instant.parse("2026-07-30T10:20:00.250Z");
    private static final Instant T2 = Instant.parse("2026-07-30T10:21:00.500Z");
    private static final String ID = "chaos-crashloop-pod-1785406530123";

    private SpringDataAiAnalysisRepository repository;
    private OpenSearchLifecycleRepositoryAdapter adapter;

    private static AiAnalysisDocument doc(String status) {
        AiAnalysisDocument doc = AiAnalysisDocument.from(PersistableAnalysis.fromEvent(new AiAnalysisEvent(
                "chaos-crashloop-pod", "ns", "CRITICAL_FAILURE", "root cause", List.of("a"), List.of(), false, "m",
                ANALYZED_AT, null)));
        ReflectionTestUtils.setField(doc, "seqNoPrimaryTerm", new SeqNoPrimaryTerm(1, 1));   // as read from the store
        doc.setStatus(status);
        if (status != null && !status.equals("PENDING")) {
            doc.setResolvedAt(T1);
            doc.setResolutionReason("first");
        }
        return doc;
    }

    /** Every read of the real repository returns a new object. */
    private static org.mockito.stubbing.Answer<Optional<AiAnalysisDocument>> fresh(String status) {
        return invocation -> Optional.of(doc(status));
    }

    private static RuntimeException statusFailure(RestStatus status) {
        return new UncategorizedElasticsearchException("client failure", new OpenSearchStatusException("s", status));
    }

    @BeforeEach
    void setUp() {
        repository = mock(SpringDataAiAnalysisRepository.class);
        adapter = new OpenSearchLifecycleRepositoryAdapter(repository);
    }

    // ── updateStatus: decisions ───────────────────────────────────────────────

    @Test
    @DisplayName("applies to a PENDING document: one read, one write with the lifecycle fields")
    void applies() {
        when(repository.findById(ID)).thenReturn(Optional.of(doc("PENDING")));

        LifecycleUpdateResult result = adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T1, "r");

        assertThat(result).isEqualTo(new LifecycleUpdateResult(LifecycleUpdateOutcome.APPLIED, AnalysisStatus.DISMISSED));
        ArgumentCaptor<AiAnalysisDocument> saved = ArgumentCaptor.forClass(AiAnalysisDocument.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo("DISMISSED");
        assertThat(saved.getValue().getResolvedAt()).isEqualTo(T1);
        assertThat(saved.getValue().getResolutionReason()).isEqualTo("r");
        verify(repository, times(1)).findById(ID);
        verifyNoMoreInteractions(repository);
    }

    @Test
    @DisplayName("S17: a document with null status is PENDING")
    void nullStatusIsPending() {
        when(repository.findById(ID)).thenReturn(Optional.of(doc(null)));
        assertThat(adapter.updateStatus(ID, AnalysisStatus.REMEDIATED, T1, "r").outcome()).isEqualTo(LifecycleUpdateOutcome.APPLIED);
    }

    @Test
    @DisplayName("S9: a missing document returns TARGET_NOT_FOUND and nothing is written")
    void missingDocument() {
        when(repository.findById(ID)).thenReturn(Optional.empty());

        assertThat(adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T1, "r")).isEqualTo(LifecycleUpdateResult.targetNotFound());

        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("S11: same terminal status -> ALREADY_APPLIED; other terminal -> REJECTED_TERMINAL; neither writes")
    void terminalStatusesAreNotWritten() {
        when(repository.findById(ID)).thenReturn(Optional.of(doc("DISMISSED")));

        assertThat(adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T2, "x"))
                .isEqualTo(new LifecycleUpdateResult(LifecycleUpdateOutcome.ALREADY_APPLIED, AnalysisStatus.DISMISSED));
        assertThat(adapter.updateStatus(ID, AnalysisStatus.REMEDIATED, T2, "x"))
                .isEqualTo(new LifecycleUpdateResult(LifecycleUpdateOutcome.REJECTED_TERMINAL, AnalysisStatus.DISMISSED));

        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("invalid arguments fail before any I/O")
    void invalidArguments() {
        assertThatThrownBy(() -> adapter.updateStatus(null, AnalysisStatus.DISMISSED, T1, "r")).isInstanceOf(InvalidLifecycleEventException.class);
        assertThatThrownBy(() -> adapter.updateStatus(ID, AnalysisStatus.PENDING, T1, "r")).isInstanceOf(InvalidLifecycleEventException.class);
        assertThatThrownBy(() -> adapter.updateStatus(ID, null, T1, "r")).isInstanceOf(InvalidLifecycleEventException.class);
        assertThatThrownBy(() -> adapter.updateStatus(ID, AnalysisStatus.DISMISSED, null, "r")).isInstanceOf(InvalidLifecycleEventException.class);
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("an unknown stored status is a permanent failure and nothing is written")
    void unknownStoredStatus() {
        AiAnalysisDocument corrupt = doc("PENDING");
        ReflectionTestUtils.setField(corrupt, "status", "SOMETHING_ELSE");
        when(repository.findById(ID)).thenReturn(Optional.of(corrupt));

        assertThatThrownBy(() -> adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T1, "r"))
                .isInstanceOf(PermanentPersistenceException.class);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("a document read without its version is never written unconditionally (programming error, nothing written)")
    void documentWithoutVersionIsNeverWritten() {
        when(repository.findById(ID)).thenAnswer(invocation -> {
            AiAnalysisDocument versionless = doc("PENDING");
            ReflectionTestUtils.setField(versionless, "seqNoPrimaryTerm", null);
            return Optional.of(versionless);
        });

        assertThatThrownBy(() -> adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T1, "r"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> adapter.save(dismissedLifecycle())).isInstanceOf(IllegalStateException.class);
        verify(repository, never()).save(any());
    }

    // ── updateStatus: conflicts (decision after the single re-read) ───────────

    @Test
    @DisplayName("a version conflict triggers exactly one re-read; the fresh state decides (terminal same / other / still pending)")
    void conflictThenReEvaluation() {
        when(repository.save(any())).thenThrow(new OptimisticLockingFailureException("seq_no/primary_term conflict"));

        when(repository.findById(ID)).thenReturn(Optional.of(doc("PENDING")), Optional.of(doc("DISMISSED")));
        assertThat(adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T2, "x").outcome()).isEqualTo(LifecycleUpdateOutcome.ALREADY_APPLIED);
        verify(repository, times(2)).findById(ID);
        verify(repository, times(1)).save(any());

        repository = mock(SpringDataAiAnalysisRepository.class);
        adapter = new OpenSearchLifecycleRepositoryAdapter(repository);
        when(repository.save(any())).thenThrow(new OptimisticLockingFailureException("conflict"));
        when(repository.findById(ID)).thenReturn(Optional.of(doc("PENDING")), Optional.of(doc("REMEDIATED")));
        assertThat(adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T2, "x"))
                .isEqualTo(new LifecycleUpdateResult(LifecycleUpdateOutcome.REJECTED_TERMINAL, AnalysisStatus.REMEDIATED));
        verify(repository, times(2)).findById(ID);
        verify(repository, times(1)).save(any());

        repository = mock(SpringDataAiAnalysisRepository.class);
        adapter = new OpenSearchLifecycleRepositoryAdapter(repository);
        when(repository.save(any())).thenThrow(new OptimisticLockingFailureException("conflict")).thenReturn(null);
        when(repository.findById(ID)).thenReturn(Optional.of(doc("PENDING")), Optional.of(doc("PENDING")));
        assertThat(adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T2, "x").outcome()).isEqualTo(LifecycleUpdateOutcome.APPLIED);
        verify(repository, times(2)).findById(ID);
        verify(repository, times(2)).save(any());
    }

    @Test
    @DisplayName("S8: a second conflict is a transient failure; at most two reads and two writes")
    void secondConflictIsTransient() {
        OptimisticLockingFailureException conflict = new OptimisticLockingFailureException("conflict");
        when(repository.findById(ID)).thenAnswer(fresh("PENDING"));
        when(repository.save(any())).thenThrow(conflict);

        assertThatThrownBy(() -> adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T1, "r"))
                .isInstanceOf(TransientPersistenceException.class)
                .hasCause(conflict);
        verify(repository, times(2)).findById(ID);
        verify(repository, times(2)).save(any());
    }

    @Test
    @DisplayName("a document that disappears during the re-read is TARGET_NOT_FOUND")
    void disappearsDuringReRead() {
        when(repository.findById(ID)).thenReturn(Optional.of(doc("PENDING")), Optional.empty());
        when(repository.save(any())).thenThrow(new OptimisticLockingFailureException("conflict"));

        assertThat(adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T1, "r")).isEqualTo(LifecycleUpdateResult.targetNotFound());
    }

    // ── updateStatus: failures that must NOT re-read or repeat the write (S27) ─

    @Test
    @DisplayName("S27: I/O, 429, 5xx, access denied and permanent failures on the write: one read, one write, typed, no re-read")
    void writeFailuresAreSingleAttempt() {
        record Case(RuntimeException failure, Class<? extends RuntimeException> expected) { }
        List<Case> cases = List.of(
                new Case(statusFailure(RestStatus.SERVICE_UNAVAILABLE), TransientPersistenceException.class),
                new Case(statusFailure(RestStatus.TOO_MANY_REQUESTS), TransientPersistenceException.class),
                new Case(statusFailure(RestStatus.GATEWAY_TIMEOUT), TransientPersistenceException.class),
                new Case(new DataAccessResourceFailureException("down"), TransientPersistenceException.class),
                new Case(new IllegalStateException("unexpected"), TransientPersistenceException.class),
                new Case(statusFailure(RestStatus.FORBIDDEN), PersistenceAccessDeniedException.class),
                new Case(statusFailure(RestStatus.BAD_REQUEST), PermanentPersistenceException.class));
        for (Case c : cases) {
            SpringDataAiAnalysisRepository repo = mock(SpringDataAiAnalysisRepository.class);
            when(repo.findById(ID)).thenReturn(Optional.of(doc("PENDING")));
            when(repo.save(any())).thenThrow(c.failure());

            assertThatThrownBy(() -> new OpenSearchLifecycleRepositoryAdapter(repo).updateStatus(ID, AnalysisStatus.DISMISSED, T1, "r"))
                    .as(c.failure().toString()).isInstanceOf(c.expected()).hasCause(c.failure());
            verify(repo, times(1)).findById(ID);
            verify(repo, times(1)).save(any());
        }
    }

    @Test
    @DisplayName("a failure while reading is typed and nothing is written")
    void readFailure() {
        when(repository.findById(anyString())).thenThrow(statusFailure(RestStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T1, "r"))
                .isInstanceOf(TransientPersistenceException.class);
        verify(repository, times(1)).findById(ID);
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("H-15 on the write: the translator's NullPointerException is transient, kept as cause, one write")
    void clientTranslationFailureOnWrite() {
        NullPointerException npe = new NullPointerException("status() is null");
        npe.setStackTrace(new StackTraceElement[]{new StackTraceElement(
                OpenSearchFailureClassifier.CLIENT_TRANSLATOR_CLASS, "isSeqNoConflict", "OpenSearchExceptionTranslator.java", 121)});
        when(repository.findById(ID)).thenReturn(Optional.of(doc("PENDING")));
        when(repository.save(any())).thenThrow(npe);

        assertThatThrownBy(() -> adapter.updateStatus(ID, AnalysisStatus.DISMISSED, T1, "r"))
                .isInstanceOf(TransientPersistenceException.class).hasCause(npe);
        verify(repository, times(1)).save(any());
    }

    // ── save(AnalysisLifecycle): the REST path ────────────────────────────────

    private static AnalysisLifecycle dismissedLifecycle() {
        AnalysisLifecycle lifecycle = new AnalysisLifecycle(ID, doc("PENDING").toDomain());
        lifecycle.dismiss("operator", LocalDateTime.of(2026, 7, 30, 10, 20));
        return lifecycle;
    }

    @Test
    @DisplayName("save(): writes the lifecycle fields of a PENDING document")
    void saveWrites() {
        when(repository.findById(ID)).thenReturn(Optional.of(doc("PENDING")));

        adapter.save(dismissedLifecycle());

        ArgumentCaptor<AiAnalysisDocument> saved = ArgumentCaptor.forClass(AiAnalysisDocument.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo("DISMISSED");
        assertThat(saved.getValue().getResolvedAt()).isEqualTo(Instant.parse("2026-07-30T10:20:00Z"));
        assertThat(saved.getValue().getResolutionReason()).isEqualTo("operator");
    }

    @Test
    @DisplayName("save(): missing -> AnalysisNotFoundException; any terminal stored status -> AnalysisAlreadyResolvedException; neither writes")
    void saveRejections() {
        when(repository.findById(ID)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> adapter.save(dismissedLifecycle())).isInstanceOf(AnalysisNotFoundException.class);

        for (String terminal : new String[]{"DISMISSED", "REMEDIATED"}) {
            when(repository.findById(ID)).thenReturn(Optional.of(doc(terminal)));
            assertThatThrownBy(() -> adapter.save(dismissedLifecycle()))
                    .isInstanceOfSatisfying(AnalysisAlreadyResolvedException.class,
                            e -> assertThat(e.getCurrentStatus()).isEqualTo(terminal));
        }
        verify(repository, never()).save(any());
    }

    @Test
    @DisplayName("save(): a conflict re-reads once; a terminal status found then is AlreadyResolved; a second conflict is transient")
    void saveConflicts() {
        when(repository.save(any())).thenThrow(new OptimisticLockingFailureException("conflict"));
        when(repository.findById(ID)).thenReturn(Optional.of(doc("PENDING")), Optional.of(doc("REMEDIATED")));
        assertThatThrownBy(() -> adapter.save(dismissedLifecycle())).isInstanceOf(AnalysisAlreadyResolvedException.class);
        verify(repository, times(2)).findById(ID);
        verify(repository, times(1)).save(any());

        repository = mock(SpringDataAiAnalysisRepository.class);
        adapter = new OpenSearchLifecycleRepositoryAdapter(repository);
        when(repository.save(any())).thenThrow(new OptimisticLockingFailureException("conflict"));
        when(repository.findById(ID)).thenAnswer(fresh("PENDING"));
        assertThatThrownBy(() -> adapter.save(dismissedLifecycle())).isInstanceOf(TransientPersistenceException.class);
        verify(repository, times(2)).findById(ID);
        verify(repository, times(2)).save(any());
    }

    @Test
    @DisplayName("save(): a non-conflict failure is typed, with one write and no re-read")
    void saveFailureIsSingleAttempt() {
        when(repository.findById(ID)).thenReturn(Optional.of(doc("PENDING")));
        when(repository.save(any())).thenThrow(statusFailure(RestStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> adapter.save(dismissedLifecycle())).isInstanceOf(TransientPersistenceException.class);
        verify(repository, times(1)).findById(ID);
        verify(repository, times(1)).save(any());
    }
}
