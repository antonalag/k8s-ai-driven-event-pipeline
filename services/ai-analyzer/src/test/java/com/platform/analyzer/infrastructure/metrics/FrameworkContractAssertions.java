package com.platform.analyzer.infrastructure.metrics;

import com.platform.analyzer.infrastructure.metrics.PrometheusExposition.Sample;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.8/20.2.9 (contract 1.1.0): assertions of the {@code frameworkMetrics} section on one
 * scrape in one exposition format. Every limit comes from the contract: a {@code seriesBudget} is the sum of the
 * samples of all the families of an entry (every sample line counts, {@code _created} included), checked per format;
 * a {@code null} budget is not approved and is never asserted (neither zero nor unlimited). Shared by
 * {@link ApprovedSeriesBudgetScrapeTest} (Spring slice) and {@link MetricsMeasurementHarnessTest} (embedded broker).
 */
final class FrameworkContractAssertions {

    static final String VERIFIED = "VERIFIED";

    private FrameworkContractAssertions() {
    }

    /** Samples of an entry: every sample whose name starts with one of the entry's Prometheus prefixes. */
    static List<Sample> samplesOf(PrometheusExposition exposition, MetricsContract.FrameworkEntry entry) {
        return exposition.samplesWithPrefix(entry.prometheusPrefixes());
    }

    /**
     * Every approved budget holds and is not vacuous (the entry exports at least one sample in this scrape); an
     * {@code empiricalCount} equals the exported samples. Returns the counts per entry (null-budget entries included,
     * for the record).
     */
    static Map<String, Integer> assertApprovedBudgets(MetricsContract contract, PrometheusExposition exposition,
                                                      String format) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (MetricsContract.FrameworkEntry entry : contract.frameworkMetrics()) {
            int samples = samplesOf(exposition, entry).size();
            counts.put(entry.family(), samples);
            if (!entry.hasApprovedBudget()) {
                System.out.printf("[1.1.0] %s %s: %d samples, seriesBudget null (no approved budget, not asserted)%n",
                        entry.family(), format, samples);
                continue;
            }
            System.out.printf("[1.1.0] %s %s: %d samples, seriesBudget %d%s%n", entry.family(), format, samples,
                    entry.seriesBudget(), entry.empiricalCount() == null ? "" : ", empiricalCount " + entry.empiricalCount());
            assertThat(samples).as(entry.family() + " exports samples (non-vacuous budget check) " + format)
                    .isPositive();
            assertThat(samples).as(entry.family() + " within seriesBudget " + format)
                    .isLessThanOrEqualTo(entry.seriesBudget());
            if (entry.empiricalCount() != null) {
                assertThat(samples).as(entry.family() + " equals empiricalCount " + format)
                        .isEqualTo(entry.empiricalCount());
            }
        }
        return counts;
    }

    /**
     * Availability of the applicable entries: a VERIFIED entry with {@code verifiedNames} exports every listed name;
     * a VERIFIED entry without the list exports at least one sample of its families.
     */
    static void assertVerifiedAvailability(MetricsContract contract, PrometheusExposition exposition, String format,
                                           Predicate<MetricsContract.FrameworkEntry> applicable) {
        Set<String> names = exposition.samples().stream().map(Sample::name).collect(Collectors.toSet());
        for (MetricsContract.FrameworkEntry entry : contract.frameworkMetrics()) {
            if (!VERIFIED.equals(entry.availability()) || !applicable.test(entry)) {
                continue;
            }
            if (entry.verifiedNames().isEmpty()) {
                assertThat(samplesOf(exposition, entry)).as(entry.family() + " VERIFIED " + format).isNotEmpty();
            } else {
                assertThat(names).as(entry.family() + " verifiedNames " + format)
                        .containsAll(entry.verifiedNames());
            }
        }
    }

    /**
     * No duplicated family or sample in the whole exposition, every sample belongs to a family, and no exported
     * family is matched by two framework entries.
     */
    static void assertNoDuplicatesAndNoOverlap(MetricsContract contract, PrometheusExposition exposition,
                                               String format) {
        assertThat(exposition.duplicatedTypes()).as("duplicated families " + format).isEmpty();
        assertThat(exposition.duplicatedSamples()).as("duplicated samples " + format).isEmpty();
        assertThat(exposition.samples()).allSatisfy(s -> assertThat(exposition.familyOf(s)).as(s.line()).isPresent());
        List<String> overlapping = new ArrayList<>();
        for (String family : exposition.types().keySet()) {
            List<String> entries = contract.frameworkMetrics().stream()
                    .filter(e -> e.prometheusPrefixes().stream().anyMatch(family::startsWith))
                    .map(MetricsContract.FrameworkEntry::family).toList();
            if (entries.size() > 1) {
                overlapping.add(family + " -> " + entries);
            }
        }
        assertThat(overlapping).as("families matched by more than one entry " + format).isEmpty();
    }
}
