package com.platform.analyzer.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * Task 3.9 (requirement 8, S18): no internal retry or waiting in the persistence adapters, the storage listener and the
 * remediation orchestrator. Retry policy belongs to the message-consumption mechanism.
 */
@DisplayName("No internal retries (task 3.9)")
class PersistenceNoRetryArchitectureTest {

    private static final String PERSISTENCE = "com.platform.analyzer.infrastructure.adapter.outbound.persistence..";
    private static final String STORAGE_LISTENER = "com.platform.analyzer.infrastructure.adapter.inbound.messaging.AiAnalysisStorageConsumer";
    private static final String ORCHESTRATOR = "com.platform.analyzer.domain.service.RemediationOrchestrator";

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.platform.analyzer");
    }

    @Test
    @DisplayName("persistence adapters, storage listener and orchestrator never sleep")
    void noSleeping() {
        noClasses().that().resideInAPackage(PERSISTENCE)
                .or().haveFullyQualifiedName(STORAGE_LISTENER)
                .or().haveFullyQualifiedName(ORCHESTRATOR)
                .should().callMethod(Thread.class, "sleep", long.class)
                .orShould().callMethod(Thread.class, "sleep", long.class, int.class)
                .orShould().callMethod(Thread.class, "sleep", java.time.Duration.class)
                .orShould().callMethod(TimeUnit.class, "sleep", long.class)
                .orShould().callMethod(Object.class, "wait", long.class)
                .check(classes);
    }

    @Test
    @DisplayName("no retry libraries or annotations in those classes")
    void noRetryLibraries() {
        noClasses().that().resideInAPackage(PERSISTENCE)
                .or().haveFullyQualifiedName(STORAGE_LISTENER)
                .or().haveFullyQualifiedName(ORCHESTRATOR)
                .should().dependOnClassesThat().resideInAnyPackage("org.springframework.retry..", "io.github.resilience4j.retry..")
                .check(classes);
    }

    @Test
    @DisplayName("no retry constants (MAX_ATTEMPTS, BASE_DELAY_MS, MAX_DELAY_MS, ...) in the persistence package")
    void noRetryConstants() {
        fields().that().areDeclaredInClassesThat().resideInAPackage(PERSISTENCE)
                .should().haveNameNotMatching("(?i).*(MAX_ATTEMPTS|BASE_DELAY|MAX_DELAY|RETRY|BACKOFF).*")
                .check(classes);
    }

    @Test
    @DisplayName("persistence adapters, storage listener and orchestrator create no threads, executors or timers")
    void noBackgroundWork() {
        noClasses().that().resideInAPackage(PERSISTENCE)
                .or().haveFullyQualifiedName(STORAGE_LISTENER)
                .or().haveFullyQualifiedName(ORCHESTRATOR)
                .should().dependOnClassesThat().areAssignableTo(java.util.concurrent.Executor.class)
                .orShould().dependOnClassesThat().areAssignableTo(java.util.Timer.class)
                .orShould().dependOnClassesThat().resideInAnyPackage("org.springframework.scheduling..")
                .check(classes);
    }
}
