package com.platform.analyzer.infrastructure.metrics;

import com.platform.analyzer.infrastructure.metrics.PrometheusExposition.Sample;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.8 (contract 1.1.0): formal check, on a real HTTP scrape of {@code /actuator/prometheus}
 * in each exposition format, of every approved {@code seriesBudget} (sum of the samples of the families of one
 * {@code frameworkMetrics} entry), of {@code empiricalCount}, of the VERIFIED availability of the entries exported by
 * the slice, and of the own-metric sample counts. Entries with a {@code null} budget are not asserted (no approved
 * budget; neither zero nor unlimited). Every value comes from the contract. Kafka and HTTP entries are checked by
 * {@code MetricsMeasurementHarnessTest}. Uses the same slice as {@link PipelineMetricsScrapeConformanceTest}.
 */
@SpringBootTest(classes = MetricsScrapeSlice.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability(tracing = false)
@DisplayName("Approved series budgets and declared own-metric samples on a real scrape (20.2.8)")
class ApprovedSeriesBudgetScrapeTest {

    static final String RESILIENCE4J = "resilience4j.circuitbreaker.*";

    private final MetricsContract contract = MetricsContract.load();

    @Autowired
    private Environment environment;

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {MetricsScrapeSlice.TEXT_FORMAT, MetricsScrapeSlice.OPENMETRICS_FORMAT})
    @DisplayName("Resilience4j: within seriesBudget, equal to empiricalCount, contract labels only, no histogram")
    void resilience4jWithinBudget(String accept) throws Exception {
        PrometheusExposition exposition = MetricsScrapeSlice.scrape(environment, accept).exposition();
        MetricsContract.FrameworkEntry entry = contract.frameworkEntry(RESILIENCE4J).orElseThrow();
        assertThat(entry.seriesBudget()).as("approved budget").isNotNull();
        List<Sample> samples = exposition.samplesWithPrefix(entry.prometheusPrefixes());
        System.out.printf("[20.2.8] %s %s: %d samples (seriesBudget %d) per family %s%n", RESILIENCE4J, accept,
                samples.size(), entry.seriesBudget(), exposition.samplesPerFamily().entrySet().stream()
                        .filter(e -> entry.prometheusPrefixes().stream().anyMatch(e.getKey()::startsWith)).toList());
        assertThat(samples).isNotEmpty();
        assertThat(samples.size()).isLessThanOrEqualTo(entry.seriesBudget());
        assertThat(entry.empiricalCount()).as("empiricalCount declared").isNotNull();
        assertThat(samples).hasSize(entry.empiricalCount());

        Set<String> allowedKeys = new LinkedHashSet<>(entry.labels().keySet());
        allowedKeys.addAll(contract.commonTags().keySet());
        for (Sample s : samples) {
            assertThat(allowedKeys).as(s.line()).containsAll(s.labels().keySet());
            entry.labels().forEach((k, allowed) -> {
                if (s.labels().containsKey(k)) {
                    assertThat(allowed).as(s.line()).contains(s.labels().get(k));
                }
            });
            assertThat(s.name()).as("no histogram or percentile on library meters: " + s.line())
                    .doesNotEndWith("_bucket");
            assertThat(s.labels()).as(s.line()).doesNotContainKey("quantile");
        }
        assertThat(samples.stream().map(s -> s.labels().get("name")).filter(Objects::nonNull).distinct().sorted())
                .containsExactlyElementsOf(entry.labels().get("name").stream().sorted().toList());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {MetricsScrapeSlice.TEXT_FORMAT, MetricsScrapeSlice.OPENMETRICS_FORMAT})
    @DisplayName("every approved seriesBudget holds per format, empiricalCount matches, null budgets are not asserted")
    void approvedBudgetsPerFormat(String accept) throws Exception {
        PrometheusExposition exposition = MetricsScrapeSlice.scrape(environment, accept).exposition();
        assertThat(contract.frameworkMetrics()).anyMatch(MetricsContract.FrameworkEntry::hasApprovedBudget);
        Map<String, Integer> counts = FrameworkContractAssertions.assertApprovedBudgets(contract, exposition,
                accept);
        // a null budget stays null (not 0, not unlimited): such an entry may export any number of samples here
        contract.frameworkMetrics().stream().filter(e -> !e.hasApprovedBudget()).forEach(e -> {
            assertThat(e.hasSeriesBudgetKey()).as(e.family() + " declares seriesBudget explicitly").isTrue();
            assertThat(e.seriesBudget()).as(e.family()).isNull();
        });
        assertThat(counts).containsOnlyKeys(contract.frameworkMetrics().stream()
                .map(MetricsContract.FrameworkEntry::family).toList());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {MetricsScrapeSlice.TEXT_FORMAT, MetricsScrapeSlice.OPENMETRICS_FORMAT})
    @DisplayName("VERIFIED entries exported by the slice are present; no duplicated family or sample, no entry overlap")
    void availabilityDuplicatesAndOverlap(String accept) throws Exception {
        PrometheusExposition exposition = MetricsScrapeSlice.scrape(environment, accept).exposition();
        FrameworkContractAssertions.assertVerifiedAvailability(contract, exposition, accept,
                e -> !FrameworkContractAssertions.samplesOf(exposition, e).isEmpty() || e.hasApprovedBudget());
        FrameworkContractAssertions.assertNoDuplicatesAndNoOverlap(contract, exposition, accept);
        assertThat(MetricsScrapeSlice.REGISTRATION_FAILURES).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {MetricsScrapeSlice.TEXT_FORMAT, MetricsScrapeSlice.OPENMETRICS_FORMAT})
    @DisplayName("own metrics: exported samples equal the contract expectedSeries, per metric and in total")
    void ownMetricSamplesEqualTheDeclaredSeries(String accept) throws Exception {
        PrometheusExposition exposition = MetricsScrapeSlice.scrape(environment, accept).exposition();
        int declaredTotal = 0;
        for (MetricsContract.OwnMetric metric : contract.ownMetrics()) {
            assertThat(metric.expectedSeries()).as(metric.name()).isNotNull();
            String p = metric.prometheusName();
            Set<String> names = metric.isTimer()
                    ? Set.of(p + "_bucket", p + "_count", p + "_sum", p + "_max") : Set.of(p);
            int exported = exposition.samples(s -> names.contains(s.name())).size();
            System.out.printf("[20.2.8] %s %s: %d samples (expectedSeries %d)%n",
                    metric.prometheusName(), accept, exported, metric.expectedSeries());
            assertThat(exported).as(metric.name()).isEqualTo(metric.expectedSeries());
            declaredTotal += metric.expectedSeries();
        }
        int ownTotal = exposition.samples(s -> s.name().startsWith(PipelineMetricsScrapeConformanceTest.OWN_PREFIX))
                .size();
        System.out.printf("[20.2.8] pipeline_* %s: %d samples (sum of expectedSeries %d)%n",
                accept, ownTotal, declaredTotal);
        assertThat(ownTotal).isEqualTo(declaredTotal);
    }
}
