package com.platform.analyzer.infrastructure.metrics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.7–20.2.9 (contract 1.1.0): structural rules of the {@code frameworkMetrics} section of the
 * approved contract, read with SnakeYAML. No value is hard-coded: availability values come from
 * {@code labelPolicy.frameworkMetrics.availability}, budgets and counts from each entry.
 */
@DisplayName("Framework section of the approved contract is well formed (1.1.0)")
class FrameworkMetricsContractStructureTest {

    private final MetricsContract contract = MetricsContract.load();

    @Test
    @DisplayName("every entry has a defined availability value and declares seriesBudget explicitly")
    void availabilityAndBudgetDeclared() {
        List<String> values = contract.availabilityValues();
        assertThat(values).isNotEmpty().contains(FrameworkContractAssertions.VERIFIED);
        for (MetricsContract.FrameworkEntry entry : contract.frameworkMetrics()) {
            assertThat(values).as(entry.family()).contains(entry.availability());
            assertThat(entry.hasSeriesBudgetKey()).as(entry.family() + " seriesBudget key").isTrue();
        }
    }

    @Test
    @DisplayName("approved budgets are positive; null stays null; an empiricalCount never exceeds its budget")
    void budgetsAndEmpiricalCounts() {
        assertThat(contract.frameworkMetrics()).anyMatch(MetricsContract.FrameworkEntry::hasApprovedBudget);
        assertThat(contract.frameworkMetrics()).anyMatch(e -> !e.hasApprovedBudget());
        for (MetricsContract.FrameworkEntry entry : contract.frameworkMetrics()) {
            if (entry.hasApprovedBudget()) {
                assertThat(entry.seriesBudget()).as(entry.family()).isPositive();
            } else {
                assertThat(entry.seriesBudget()).as(entry.family()).isNull();
            }
            if (entry.empiricalCount() != null) {
                assertThat(entry.hasApprovedBudget()).as(entry.family() + " empiricalCount needs a budget").isTrue();
                assertThat(entry.empiricalCount()).as(entry.family()).isPositive()
                        .isLessThanOrEqualTo(entry.seriesBudget());
            }
        }
    }

    @Test
    @DisplayName("Prometheus prefixes of different entries never overlap")
    void prefixesDoNotOverlap() {
        List<MetricsContract.FrameworkEntry> entries = contract.frameworkMetrics();
        assertThat(entries).extracting(MetricsContract.FrameworkEntry::family).doesNotHaveDuplicates();
        for (MetricsContract.FrameworkEntry a : entries) {
            for (MetricsContract.FrameworkEntry b : entries) {
                if (a == b) {
                    continue;
                }
                for (String pa : a.prometheusPrefixes()) {
                    for (String pb : b.prometheusPrefixes()) {
                        assertThat(pa.startsWith(pb)).as(a.family() + " / " + b.family()).isFalse();
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("verifiedNames belong to their entry, are unique, and only VERIFIED entries list them")
    void verifiedNamesBelongToTheirEntry() {
        assertThat(contract.frameworkMetrics()).anyMatch(e -> !e.verifiedNames().isEmpty());
        for (MetricsContract.FrameworkEntry entry : contract.frameworkMetrics()) {
            assertThat(entry.verifiedNames()).as(entry.family()).doesNotHaveDuplicates();
            entry.verifiedNames().forEach(name -> assertThat(entry.prometheusPrefixes())
                    .as(name).anyMatch(name::startsWith));
            if (!entry.verifiedNames().isEmpty()) {
                assertThat(entry.availability()).as(entry.family()).isEqualTo(FrameworkContractAssertions.VERIFIED);
            }
        }
    }

    @Test
    @DisplayName("a superseded identifier is no longer an entry and is shared by the entries that replace it")
    void supersededIdentifiersAreRetired() {
        Set<String> families = contract.frameworkMetrics().stream().map(MetricsContract.FrameworkEntry::family)
                .collect(Collectors.toSet());
        List<MetricsContract.FrameworkEntry> superseding = contract.frameworkMetrics().stream()
                .filter(e -> e.supersedes() != null).toList();
        for (MetricsContract.FrameworkEntry entry : superseding) {
            assertThat(entry.supersedes()).as(entry.family()).isNotBlank();
            assertThat(families).as(entry.family() + " supersedes " + entry.supersedes())
                    .doesNotContain(entry.supersedes());
            // the retired identifier lists the families of its successors (e.g. "a.*, b.*" -> a.*, b.*)
            Set<String> parts = Set.of(entry.supersedes().split(",\\s*"));
            assertThat(parts).as(entry.family()).contains(entry.family());
        }
    }
}
