package com.platform.analyzer.architecture;

import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AiAnalysisStorageConsumer;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.AiAnalysisDocument;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.OpenSearchLifecycleRepositoryAdapter;
import com.platform.analyzer.infrastructure.adapter.outbound.persistence.SpringDataAiAnalysisRepository;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.annotation.KafkaListener;

import java.time.Instant;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;

/**
 * Task 3.9 (scenarios S24 and S28; requirements 2.1, 2.8, 5.8): the explicit create-only contract cannot be bypassed.
 */
@DisplayName("Create-only persistence contract (task 3.9)")
class PersistenceContractArchitectureTest {

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.platform.analyzer");
    }

    @Test
    @DisplayName("S28: the port has no save, and no implementation declares save(AiAnalysis)")
    void noLegacySave() {
        noMethods().that().areDeclaredIn(AiAnalysisRepositoryPort.class)
                .should().haveName("save")
                .check(classes);
        noMethods().that().areDeclaredInClassesThat().implement(AiAnalysisRepositoryPort.class)
                .should().haveName("save")
                .check(classes);
        noMethods().that().areDeclaredInClassesThat().implement(AiAnalysisRepositoryPort.class)
                .should().haveRawParameterTypes(AiAnalysis.class)
                .check(classes);
    }

    @Test
    @DisplayName("S28: the Spring Data save/saveAll of the analysis repository is called only by the lifecycle adapter")
    void springDataSaveOnlyFromLifecycleAdapter() {
        DescribedPredicate<JavaMethodCall> springDataWrite = new DescribedPredicate<>("a Spring Data write on SpringDataAiAnalysisRepository") {
            @Override
            public boolean test(JavaMethodCall call) {
                String name = call.getTarget().getName();
                return (name.equals("save") || name.equals("saveAll"))
                        && call.getTargetOwner().isAssignableTo(SpringDataAiAnalysisRepository.class);
            }
        };
        noClasses().that().areNotAssignableTo(OpenSearchLifecycleRepositoryAdapter.class)
                .should().callMethodWhere(springDataWrite)
                .check(classes);
    }

    @Test
    @DisplayName("S28: AiAnalysisDocument has no factory that builds identity from a bare AiAnalysis and reads no clock")
    void documentHasNoIdentityGeneratingFactory() {
        noMethods().that().areDeclaredIn(AiAnalysisDocument.class).and().haveName("from")
                .should().haveRawParameterTypes(AiAnalysis.class)
                .check(classes);
        noClasses().that().areAssignableTo(AiAnalysisDocument.class)
                .should().callMethod(Instant.class, "now")
                .orShould().callMethod(System.class, "currentTimeMillis")
                .check(classes);
    }

    @Test
    @DisplayName("S24: the remediation orchestrator has no Kafka, scheduling or executor dependency, hence no recovery path")
    void orchestratorHasNoRecoveryMechanism() {
        noClasses().that().haveFullyQualifiedName("com.platform.analyzer.domain.service.RemediationOrchestrator")
                .should().dependOnClassesThat().resideInAnyPackage("org.springframework.kafka..", "org.apache.kafka..",
                        "org.springframework.scheduling..", "org.springframework.retry..")
                .orShould().dependOnClassesThat().areAssignableTo(java.util.concurrent.Executor.class)
                .orShould().dependOnClassesThat().areAssignableTo(java.util.Timer.class)
                .check(classes);
    }

    @Test
    @DisplayName("S29: the storage listener receives raw bytes and depends on no Kafka deserializer")
    void storageListenerReceivesBytes() {
        methods().that().areDeclaredIn(AiAnalysisStorageConsumer.class).and().areAnnotatedWith(KafkaListener.class)
                .should().haveRawParameterTypes(byte[].class)
                .check(classes);
        noClasses().that().areAssignableTo(AiAnalysisStorageConsumer.class)
                .should().dependOnClassesThat().resideInAPackage("org.springframework.kafka.support.serializer..")
                .orShould().dependOnClassesThat().haveFullyQualifiedName("com.fasterxml.jackson.databind.JsonNode")
                .check(classes);
    }
}
