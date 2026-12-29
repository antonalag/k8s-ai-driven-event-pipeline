package com.platform.analyzer.architecture;

import com.platform.analyzer.domain.exception.DocumentIdCollisionException;
import com.platform.analyzer.domain.exception.InvalidAnalysisEventException;
import com.platform.analyzer.domain.exception.InvalidLifecycleEventException;
import com.platform.analyzer.domain.exception.LifecycleTargetNotFoundException;
import com.platform.analyzer.domain.exception.PermanentPersistenceException;
import com.platform.analyzer.domain.exception.PersistenceAccessDeniedException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.valueobject.AnalysisId;
import com.platform.analyzer.domain.model.valueobject.LifecycleUpdateResult;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** Task 2.5: the identity classes read no clock and the new exceptions stay out of the HTTP handler hierarchy. */
@DisplayName("Persistence domain classes (task 2.5)")
class PersistenceDomainArchitectureTest {

    private static final JavaClasses IDENTITY = new ClassFileImporter()
            .importClasses(AnalysisId.class, PersistableAnalysis.class, LifecycleUpdateResult.class);

    @Test
    @DisplayName("identity classes never read a clock (no Instant.now, LocalDateTime.now, System.currentTimeMillis, Clock)")
    void noClockAccess() {
        noClasses().should().callMethod(Instant.class, "now")
                .orShould().callMethod(Instant.class, "now", Clock.class)
                .orShould().callMethod(LocalDateTime.class, "now")
                .orShould().callMethod(System.class, "currentTimeMillis")
                .orShould().dependOnClassesThat().areAssignableTo(Clock.class)
                .check(IDENTITY);
    }

    @Test
    @DisplayName("new exceptions do not extend any exception that has an HTTP handler")
    void noHandledSuperclass() {
        JavaClasses exceptions = new ClassFileImporter().importClasses(
                TransientPersistenceException.class, PermanentPersistenceException.class,
                InvalidAnalysisEventException.class, InvalidLifecycleEventException.class,
                DocumentIdCollisionException.class, PersistenceAccessDeniedException.class,
                LifecycleTargetNotFoundException.class);
        noClasses().should().beAssignableTo(com.platform.analyzer.domain.exception.AiAnalysisException.class)
                .orShould().beAssignableTo(com.platform.analyzer.domain.exception.RemediationException.class)
                .orShould().beAssignableTo(com.platform.analyzer.domain.exception.AnalysisNotFoundException.class)
                .orShould().beAssignableTo(com.platform.analyzer.domain.exception.AnalysisAlreadyResolvedException.class)
                .check(exceptions);
    }
}
