package com.platform.analyzer.domain.exception;

import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;
import com.platform.analyzer.domain.model.valueobject.LifecycleUpdateResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Persistence exceptions and results (tasks 2.2 and 2.3)")
class PersistenceExceptionsTest {

    @Test
    @DisplayName("Transient and Permanent are separate unchecked families")
    void families() {
        assertThat(new TransientPersistenceException("x")).isInstanceOf(RuntimeException.class)
                .isNotInstanceOf(PermanentPersistenceException.class);
        assertThat(new PermanentPersistenceException("x")).isInstanceOf(RuntimeException.class)
                .isNotInstanceOf(TransientPersistenceException.class);
    }

    @Test
    @DisplayName("each subtype belongs to the family required by requirement 6/7")
    void subtypes() {
        assertThat(new InvalidAnalysisEventException("x")).isInstanceOf(PermanentPersistenceException.class);
        assertThat(new InvalidLifecycleEventException("x")).isInstanceOf(PermanentPersistenceException.class);
        assertThat(new DocumentIdCollisionException("id", List.of("verdict"))).isInstanceOf(PermanentPersistenceException.class);
        assertThat(new PersistenceAccessDeniedException("x", new RuntimeException()))
                .isInstanceOf(PermanentPersistenceException.class);
        assertThat(new LifecycleTargetNotFoundException("id", "DISMISSED", Instant.EPOCH))
                .isInstanceOf(TransientPersistenceException.class);
    }

    @Test
    @DisplayName("the original cause is kept")
    void causeIsKept() {
        RuntimeException cause = new RuntimeException("original");
        assertThat(new TransientPersistenceException("t", cause).getCause()).isSameAs(cause);
        assertThat(new PermanentPersistenceException("p", cause).getCause()).isSameAs(cause);
        assertThat(new PersistenceAccessDeniedException("a", cause).getCause()).isSameAs(cause);
    }

    @Test
    @DisplayName("collision carries the id and the field NAMES only, never values")
    void collisionCarriesNamesOnly() {
        DocumentIdCollisionException e = new DocumentIdCollisionException("pod-1", List.of("verdict", "modelUsed"));
        assertThat(e.getDocumentId()).isEqualTo("pod-1");
        assertThat(e.getDifferingFields()).containsExactly("verdict", "modelUsed");
        assertThat(e.getMessage()).contains("pod-1", "verdict", "modelUsed");
        assertThatThrownBy(() -> e.getDifferingFields().add("x")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("lifecycle target not found carries what is needed to replay the event")
    void lifecycleNotFoundCarriesReplayData() {
        Instant resolvedAt = Instant.parse("2026-07-30T10:20:00.250Z");
        LifecycleTargetNotFoundException e = new LifecycleTargetNotFoundException("pod-1785406530123", "DISMISSED", resolvedAt);
        assertThat(e.getAnalysisId()).isEqualTo("pod-1785406530123");
        assertThat(e.getNewStatus()).isEqualTo("DISMISSED");
        assertThat(e.getResolvedAt()).isEqualTo(resolvedAt);
        assertThat(e.getMessage()).contains("pod-1785406530123", "DISMISSED", resolvedAt.toString());
    }

    @Test
    @DisplayName("LifecycleUpdateResult: status required except for TARGET_NOT_FOUND, where it must be null")
    void lifecycleUpdateResultInvariants() {
        assertThat(new LifecycleUpdateResult(LifecycleUpdateOutcome.APPLIED, AnalysisStatus.DISMISSED).currentStatus())
                .isEqualTo(AnalysisStatus.DISMISSED);
        assertThat(LifecycleUpdateResult.targetNotFound().outcome()).isEqualTo(LifecycleUpdateOutcome.TARGET_NOT_FOUND);
        assertThat(LifecycleUpdateResult.targetNotFound().currentStatus()).isNull();

        assertThatThrownBy(() -> new LifecycleUpdateResult(null, AnalysisStatus.DISMISSED))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LifecycleUpdateResult(LifecycleUpdateOutcome.APPLIED, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LifecycleUpdateResult(LifecycleUpdateOutcome.TARGET_NOT_FOUND, AnalysisStatus.PENDING))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
