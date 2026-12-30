package com.platform.analyzer.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * ArchUnit tests validating MCP Intelligence Layer architecture compliance.
 * Ensures Clean Architecture rules are enforced for all MCP-related classes.
 */
class McpArchitectureTest {

    private static JavaClasses importedClasses;

    @BeforeAll
    static void setup() {
        importedClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.platform.analyzer");
    }

    @Test
    void mcpContextPortShouldResideInDomainPortsPackage() {
        classes()
                .that().haveSimpleName("McpContextPort")
                .should().resideInAPackage("com.platform.analyzer.domain.port.outbound")
                .because("McpContextPort is a domain port and must reside in domain.port.outbound")
                .check(importedClasses);
    }

    @Test
    void enrichedContextShouldResideInDomainModelPackage() {
        classes()
                .that().haveSimpleName("EnrichedContext")
                .should().resideInAPackage("com.platform.analyzer.domain.model.valueobject")
                .because("EnrichedContext is a domain value object and must reside in domain.model.valueobject")
                .check(importedClasses);
    }

    @Test
    void domainLayerShouldNotImportInfrastructure() {
        noClasses()
                .that().resideInAnyPackage("com.platform.analyzer.domain..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("com.platform.analyzer.infrastructure..")
                .because("Domain layer must not depend on infrastructure — Clean Architecture")
                .check(importedClasses);
    }

    @Test
    void mcpClientAdapterShouldImplementMcpContextPort() {
        classes()
                .that().haveSimpleName("McpClientAdapter")
                .should().implement(com.platform.analyzer.domain.port.outbound.McpContextPort.class)
                .because("McpClientAdapter is the infrastructure adapter for McpContextPort")
                .check(importedClasses);
    }

    @Test
    void mcpClientAdapterShouldResideInInfrastructureClientMcpPackage() {
        classes()
                .that().haveSimpleName("McpClientAdapter")
                .should().resideInAPackage("com.platform.analyzer.infrastructure.adapter.outbound.mcp")
                .because("McpClientAdapter is an infrastructure adapter and must reside in infrastructure.adapter.outbound.mcp")
                .check(importedClasses);
    }

    @Test
    void resilientMcpContextAdapterShouldResideInResiliencePackage() {
        classes()
                .that().haveSimpleName("ResilientMcpContextAdapter")
                .should().resideInAPackage("com.platform.analyzer.infrastructure.adapter.outbound.resilience")
                .because("ResilientMcpContextAdapter is a resilience decorator in infrastructure.adapter.outbound.resilience")
                .check(importedClasses);
    }
}
