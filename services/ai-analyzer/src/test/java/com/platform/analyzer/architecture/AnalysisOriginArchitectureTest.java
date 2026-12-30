package com.platform.analyzer.architecture;

import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.PodEventConsumer;
import com.platform.analyzer.infrastructure.adapter.outbound.resilience.ResilientAiLanguageModelAdapter;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaFieldAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T5 (pipeline-observability 20.2.0): only the AI resilience decorator sets {@link AnalysisOrigin#FALLBACK};
 * the domain stays free of Jackson and Micrometer. Read access to {@code FALLBACK} is also allowed to
 * {@link PodEventConsumer}, which classifies the {@code processed} outcome (20.2.2, requirements.md 16.2(b)).
 */
@Tag("Feature: pipeline-observability")
class AnalysisOriginArchitectureTest {

    private static JavaClasses production;

    @BeforeAll
    static void importProductionClasses() {
        production = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.platform.analyzer");
    }

    @Test
    void onlyTheDecoratorAccessesFallback() {
        noClasses()
                .that().doNotHaveFullyQualifiedName(ResilientAiLanguageModelAdapter.class.getName())
                .and().doNotHaveFullyQualifiedName(AnalysisOrigin.class.getName())
                .and().doNotHaveFullyQualifiedName(PodEventConsumer.class.getName())
                .should().accessField(AnalysisOrigin.class, "FALLBACK")
                .because("FALLBACK is set only by ResilientAiLanguageModelAdapter.buildDegradedAnalysis (R4) and read "
                        + "only by PodEventConsumer to classify the processed outcome (20.2.2)")
                .check(production);
    }

    @Test
    void theReadAllowanceIsNotVacuousTheConsumerReadsFallbackInOnPodEvent() {
        var accesses = production.get(PodEventConsumer.class).getFieldAccessesFromSelf().stream()
                .filter(access -> access.getTarget().getOwner().isEquivalentTo(AnalysisOrigin.class))
                .filter(access -> access.getTarget().getName().equals("FALLBACK"))
                .map(access -> access.getOrigin().getName())
                .toList();

        assertThat(accesses).containsExactly("onPodEvent");
    }

    @Test
    void onlyTheDecoratorCallsTheCanonicalConstructorThatCarriesTheOrigin() {
        noClasses()
                .that().doNotHaveFullyQualifiedName(ResilientAiLanguageModelAdapter.class.getName())
                .and().doNotHaveFullyQualifiedName(AiAnalysis.class.getName())
                .should().callConstructor(AiAnalysis.class,
                        String.class, String.class, String.class, String.class, List.class, List.class,
                        boolean.class, String.class, AnalysisOrigin.class)
                .because("every other production call site must use the constructors that yield REGULAR (R4)")
                .check(production);
    }

    @Test
    void theRuleIsNotVacuousTheDecoratorDoesAccessFallbackInBuildDegradedAnalysis() {
        var accesses = production.get(ResilientAiLanguageModelAdapter.class).getFieldAccessesFromSelf().stream()
                .filter(access -> access.getTarget().getOwner().isEquivalentTo(AnalysisOrigin.class))
                .filter(access -> access.getTarget().getName().equals("FALLBACK"))
                .map(JavaFieldAccess::getOrigin)
                .map(origin -> origin.getName())
                .toList();

        assertThat(accesses).containsExactly("buildDegradedAnalysis");
    }

    @Test
    void domainDoesNotDependOnJacksonOrMicrometer() {
        noClasses()
                .that().resideInAPackage("com.platform.analyzer.domain..")
                .should().dependOnClassesThat().resideInAnyPackage("com.fasterxml.jackson..", "io.micrometer..")
                .check(production);
    }
}
