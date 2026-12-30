package com.platform.analyzer.architecture;

import com.platform.analyzer.domain.model.enums.AiAnalysisOutcome;
import com.platform.analyzer.domain.model.enums.AiProvider;
import com.platform.analyzer.domain.model.enums.DiscardReason;
import com.platform.analyzer.domain.model.enums.DismissalOutcome;
import com.platform.analyzer.domain.model.enums.HandoffEventKind;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.enums.ProcessedOutcome;
import com.platform.analyzer.domain.model.enums.RemediationAction;
import com.platform.analyzer.domain.model.enums.RemediationOutcome;
import com.platform.analyzer.domain.port.outbound.AiAnalysisMetricsPort;
import com.platform.analyzer.domain.port.outbound.DismissalMetricsPort;
import com.platform.analyzer.domain.port.outbound.EventFlowMetricsPort;
import com.platform.analyzer.domain.port.outbound.MessagingHandoffMetricsPort;
import com.platform.analyzer.domain.port.outbound.RemediationMetricsPort;
import com.platform.analyzer.domain.port.outbound.RemediationVerdictMetricsPort;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.1: contracts of the five metrics ports and their placement. The rule that forbids
 * Micrometer in the whole {@code domain..} is the existing one of {@code AnalysisOriginArchitectureTest}
 * (reused, not duplicated); this class proves it is not vacuous for the new types.
 */
class MetricsPortsArchitectureTest {

    private static final String METRICS_PACKAGE = "com.platform.analyzer.infrastructure.adapter.outbound.metrics";

    private static final List<Class<?>> PORTS = List.of(EventFlowMetricsPort.class, AiAnalysisMetricsPort.class,
            RemediationMetricsPort.class, DismissalMetricsPort.class, MessagingHandoffMetricsPort.class);

    private static final List<Class<?>> LABEL_ENUMS = List.of(ProcessedOutcome.class, DiscardReason.class,
            AiProvider.class, AiAnalysisOutcome.class, RemediationAction.class, RemediationOutcome.class,
            DismissalOutcome.class, HandoffEventKind.class);

    private static JavaClasses production;

    @BeforeAll
    static void importProductionClasses() {
        production = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.platform.analyzer");
    }

    private static List<String> signatures(Class<?> port) {
        return Arrays.stream(port.getDeclaredMethods())
                .map(m -> m.getReturnType().getSimpleName() + " " + m.getName() + Arrays.stream(m.getParameterTypes())
                        .map(Class::getSimpleName).toList())
                .sorted().toList();
    }

    @Test
    void portsHaveExactlyTheApprovedSignatures() {
        assertThat(signatures(EventFlowMetricsPort.class)).containsExactly(
                "void discarded[DiscardReason]", "void processed[ProcessedOutcome]", "void received[PodPhase]");
        assertThat(signatures(AiAnalysisMetricsPort.class))
                .containsExactly("void record[AiProvider, AiAnalysisOutcome, Duration]");
        assertThat(signatures(RemediationMetricsPort.class))
                .containsExactly("void record[RemediationAction, RemediationOutcome]");
        assertThat(signatures(DismissalMetricsPort.class)).containsExactly("void record[DismissalOutcome]");
        assertThat(signatures(MessagingHandoffMetricsPort.class)).containsExactly("void failure[HandoffEventKind]");
        // parameter types are the domain types, not look-alikes
        assertThat(Arrays.stream(EventFlowMetricsPort.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("received")).map(Method::getParameterTypes).findFirst().orElseThrow())
                .containsExactly(PodPhase.class);
        assertThat(Arrays.stream(AiAnalysisMetricsPort.class.getDeclaredMethods()).findFirst().orElseThrow()
                .getParameterTypes()).containsExactly(AiProvider.class, AiAnalysisOutcome.class, Duration.class);
    }

    @Test
    void portsAreDomainInterfacesAndEnumsAreDomainTypes() {
        PORTS.forEach(port -> {
            assertThat(port.isInterface()).as(port.getSimpleName()).isTrue();
            assertThat(port.getPackageName()).isEqualTo("com.platform.analyzer.domain.port.outbound");
        });
        LABEL_ENUMS.forEach(type -> {
            assertThat(type.isEnum()).as(type.getSimpleName()).isTrue();
            assertThat(type.getPackageName()).isEqualTo("com.platform.analyzer.domain.model.enums");
        });
    }

    @Test
    void portImplementationsResideOnlyInTheMetricsAdapterPackage() {
        PORTS.forEach(port -> classes()
                .that().implement(port)
                .should().resideInAPackage(METRICS_PACKAGE)
                .because("metrics adapters live in infrastructure/adapter/outbound/metrics (20.2.1, D3)")
                .check(production));
    }

    @Test
    void thePlacementRuleIsNotVacuousEachPortHasExactlyOneMicrometerAdapter() {
        Map<Class<?>, String> expected = Map.of(
                EventFlowMetricsPort.class, "MicrometerEventFlowMetrics",
                AiAnalysisMetricsPort.class, "MicrometerAiAnalysisMetrics",
                RemediationMetricsPort.class, "MicrometerRemediationMetrics",
                DismissalMetricsPort.class, "MicrometerDismissalMetrics",
                MessagingHandoffMetricsPort.class, "MicrometerMessagingHandoffMetrics");
        expected.forEach((port, adapter) -> {
            List<JavaClass> impls = production.stream()
                    .filter(c -> !c.isInterface() && c.isAssignableTo(port)).toList();
            assertThat(impls).as(port.getSimpleName()).hasSize(1);
            assertThat(impls.get(0).getFullName()).isEqualTo(METRICS_PACKAGE + "." + adapter);
        });
    }

    @Test
    void theExistingDomainMicrometerRuleIsNotVacuousForTheNewTypes() {
        // The rule domainDoesNotDependOnJacksonOrMicrometer (AnalysisOriginArchitectureTest) applies to domain..;
        // the new ports and enums are part of that set, and the adapters do depend on Micrometer.
        PORTS.forEach(port -> assertThat(production.contain(port)).as(port.getSimpleName()).isTrue());
        LABEL_ENUMS.forEach(type -> assertThat(production.contain(type)).as(type.getSimpleName()).isTrue());
        assertThat(production.stream()
                .filter(c -> c.getPackageName().startsWith("com.platform.analyzer.domain"))
                .filter(c -> PORTS.stream().anyMatch(c::isEquivalentTo) || LABEL_ENUMS.stream().anyMatch(c::isEquivalentTo))
                .count()).isEqualTo(PORTS.size() + LABEL_ENUMS.size());
        assertThat(production.get(METRICS_PACKAGE + ".MicrometerEventFlowMetrics").getDirectDependenciesFromSelf())
                .anyMatch(d -> d.getTargetClass().getPackageName().startsWith("io.micrometer"));
    }

    @Test
    void micrometerStaysInInfrastructure() {
        noClasses()
                .that().resideOutsideOfPackage("com.platform.analyzer.infrastructure..")
                .should().dependOnClassesThat().resideInAPackage("io.micrometer..")
                .check(production);
    }

    @Test
    void theProtectedPortIsUnchangedAndStillHasItsSingleAdapter() {
        assertThat(signatures(RemediationVerdictMetricsPort.class))
                .containsExactly("void recordHealthyVerdictPersistenceFailure[FailureClass]");
        assertThat(production.stream().filter(c -> !c.isInterface() && c.isAssignableTo(RemediationVerdictMetricsPort.class))
                .map(JavaClass::getSimpleName).toList()).containsExactly("MicrometerRemediationVerdictMetrics");
    }
}
