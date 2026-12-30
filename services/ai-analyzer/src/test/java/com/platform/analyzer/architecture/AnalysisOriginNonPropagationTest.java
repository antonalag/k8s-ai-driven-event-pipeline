package com.platform.analyzer.architecture;

import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T6 (pipeline-observability 20.2.0): the structural origin does not propagate to the Kafka event, REST DTOs,
 * OpenSearch documents or the messaging adapters.
 */
@Tag("Feature: pipeline-observability")
class AnalysisOriginNonPropagationTest {

    private static final KubernetesEvent SOURCE =
            new KubernetesEvent("api-7d9f8b-xkp2q", "prod", PodPhase.Failed, Instant.parse("2026-01-01T00:00:00Z"));

    private static JavaClasses production;

    @BeforeAll
    static void importProductionClasses() {
        production = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.platform.analyzer");
    }

    private static AiAnalysis analysis(AnalysisOrigin origin) {
        return new AiAnalysis("api-7d9f8b-xkp2q", "prod", "DEGRADED", "cause", List.of("a"),
                List.of(), false, "unknown", origin);
    }

    @Test
    void aiAnalysisEventIsIdenticalForRegularAndFallbackInputs() {
        AiAnalysisEvent regular = AiAnalysisEvent.from(analysis(AnalysisOrigin.REGULAR), SOURCE);
        AiAnalysisEvent fallback = AiAnalysisEvent.from(analysis(AnalysisOrigin.FALLBACK), SOURCE);

        assertThat(fallback).usingRecursiveComparison().ignoringFields("analyzedAt").isEqualTo(regular);
    }

    @Test
    void aiAnalysisEventHasNoOriginComponent() {
        assertThat(Arrays.stream(AiAnalysisEvent.class.getRecordComponents()))
                .noneMatch(c -> c.getName().equals("origin") || c.getType().equals(AnalysisOrigin.class));
    }

    @Test
    void eventsDtosDocumentsAndMessagingDoNotDependOnTheOrigin() {
        noClasses()
                .that().resideInAnyPackage(
                        "com.platform.analyzer.domain.model.event..",
                        "com.platform.analyzer.infrastructure.adapter.inbound.web..",
                        "com.platform.analyzer.infrastructure.adapter.outbound.persistence..",
                        "com.platform.analyzer.infrastructure.adapter.outbound.messaging..")
                .should().dependOnClassesThat().areAssignableTo(AnalysisOrigin.class)
                .because("the origin is an in-process signal only (requirements.md 16.5)")
                .check(production);
    }
}
