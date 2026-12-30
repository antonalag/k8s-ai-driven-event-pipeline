package com.platform.analyzer.infrastructure.metrics;

import com.platform.analyzer.infrastructure.metrics.MetricsScrapeSlice.Scrape;
import com.platform.analyzer.infrastructure.metrics.PrometheusExposition.Sample;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.7, layer 2 (exported names): a real HTTP scrape of {@code /actuator/prometheus} on the
 * management port, in the text format 0.0.4 and in OpenMetrics 1.0.0 (explicit {@code Accept}), checked against the
 * approved contract read with SnakeYAML. Verifies the {@code prometheusName} derivation (dots to underscores, unit
 * suffix only on the Timer, {@code _total} on counters), Prometheus types per format, timer families
 * ({@code _bucket}/{@code _count}/{@code _sum} plus the {@code _max} gauge), exact buckets and {@code +Inf}, label
 * keys and closed sets, every allowed combination exported once, the common tag exactly once, no {@code _created}
 * sample, no unexpected {@code pipeline_*} family, no duplicated family or sample and no registration failure.
 */
@SpringBootTest(classes = MetricsScrapeSlice.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability(tracing = false)
@DisplayName("Own metrics on a real /actuator/prometheus scrape conform to the contract (20.2.7)")
class PipelineMetricsScrapeConformanceTest {

    static final String OWN_PREFIX = "pipeline_";

    private final MetricsContract contract = MetricsContract.load();

    @Autowired
    private Environment environment;

    /** The Prometheus name the registry derives from a contract entry. */
    static String derivedPrometheusName(MetricsContract.OwnMetric metric) {
        String base = metric.name().replace('.', '_');
        return metric.isTimer() ? base + "_seconds" : base + "_total";
    }

    /** Family name ({@code # TYPE}) of an own metric in a format: OpenMetrics drops {@code _total} for counters. */
    static String familyName(MetricsContract.OwnMetric metric, String accept) {
        String name = metric.prometheusName();
        return metric.isCounter() && accept.equals(MetricsScrapeSlice.OPENMETRICS_FORMAT)
                ? name.substring(0, name.length() - "_total".length()) : name;
    }

    /** Exported samples per allowed label combination. */
    static int samplesPerCombination(MetricsContract.OwnMetric metric) {
        return metric.isTimer() ? metric.histogramBucketsSeconds().size() + 1 + 2 + 1 : 1;
    }

    private static List<Sample> samplesOf(PrometheusExposition exposition, MetricsContract.OwnMetric metric) {
        String p = metric.prometheusName();
        Set<String> names = metric.isTimer() ? Set.of(p + "_bucket", p + "_count", p + "_sum", p + "_max") : Set.of(p);
        return exposition.samples(s -> names.contains(s.name()));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {MetricsScrapeSlice.TEXT_FORMAT, MetricsScrapeSlice.OPENMETRICS_FORMAT})
    @DisplayName("format negotiated as requested; prometheusName derivation and Prometheus types per format")
    void namesAndTypes(String accept) throws Exception {
        Scrape scrape = MetricsScrapeSlice.scrape(environment, accept);
        assertThat(scrape.status()).isEqualTo(200);
        assertThat(scrape.contentType()).startsWith(accept.substring(0, accept.indexOf(";charset")));
        Map<String, String> types = scrape.exposition().types();
        for (MetricsContract.OwnMetric metric : contract.ownMetrics()) {
            assertThat(metric.prometheusName()).as(metric.name()).isEqualTo(derivedPrometheusName(metric));
            String family = familyName(metric, accept);
            if (metric.isCounter()) {
                assertThat(types).as(metric.name()).containsEntry(family, "counter");
            } else {
                assertThat(types).as(metric.name()).containsEntry(family, "histogram");
                assertThat(types).as(metric.name() + " max").containsEntry(metric.prometheusName() + "_max", "gauge");
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {MetricsScrapeSlice.TEXT_FORMAT, MetricsScrapeSlice.OPENMETRICS_FORMAT})
    @DisplayName("labels, closed sets, every combination once, buckets with +Inf, common tag once, no _created")
    void labelsCombinationsAndBuckets(String accept) throws Exception {
        PrometheusExposition exposition = MetricsScrapeSlice.scrape(environment, accept).exposition();
        Map<String, String> common = contract.commonTags();
        for (MetricsContract.OwnMetric metric : contract.ownMetrics()) {
            List<Sample> samples = samplesOf(exposition, metric);
            assertThat(samples).as(metric.name())
                    .hasSize(metric.allowedCombinations() * samplesPerCombination(metric));
            Set<List<String>> combinations = new HashSet<>();
            for (Sample s : samples) {
                Set<String> expectedKeys = new LinkedHashSet<>(metric.labels().keySet());
                expectedKeys.addAll(common.keySet());
                if (s.name().endsWith("_bucket")) {
                    expectedKeys.add("le");
                }
                assertThat(s.labels().keySet()).as(s.line()).isEqualTo(expectedKeys);
                common.forEach((k, v) -> {
                    assertThat(s.labels()).as(s.line()).containsEntry(k, v);
                    assertThat(s.line().split(k + "=", -1)).as("common tag once: " + s.line()).hasSize(2);
                });
                metric.labels().forEach((k, allowed) -> assertThat(allowed).as(s.line()).contains(s.labels().get(k)));
                combinations.add(metric.labels().keySet().stream().map(k -> s.labels().get(k)).toList());
            }
            assertThat(combinations).as(metric.name()).hasSize(metric.allowedCombinations());
            if (metric.isTimer()) {
                Map<List<String>, List<Double>> les = new LinkedHashMap<>();
                samples.stream().filter(s -> s.name().endsWith("_bucket")).forEach(s -> les.computeIfAbsent(
                        metric.labels().keySet().stream().map(k -> s.labels().get(k)).toList(),
                        k -> new ArrayList<>()).add(Double.parseDouble(s.labels().get("le").replace("+Inf", "Infinity"))));
                List<Double> expected = new ArrayList<>(metric.histogramBucketsSeconds());
                expected.add(Double.POSITIVE_INFINITY);
                assertThat(les).as(metric.name()).hasSize(metric.allowedCombinations());
                les.forEach((combination, values) -> assertThat(values).as(metric.name() + combination)
                        .containsExactlyElementsOf(expected));
            }
        }
        assertThat(exposition.samples(s -> s.name().startsWith(OWN_PREFIX) && s.name().endsWith("_created")))
                .as("no _created sample").isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {MetricsScrapeSlice.TEXT_FORMAT, MetricsScrapeSlice.OPENMETRICS_FORMAT})
    @DisplayName("no unexpected or duplicated own family or sample and no registration failure")
    void noUnexpectedOrDuplicated(String accept) throws Exception {
        PrometheusExposition exposition = MetricsScrapeSlice.scrape(environment, accept).exposition();
        Set<String> expectedFamilies = new HashSet<>();
        Set<String> expectedSampleNames = new HashSet<>();
        for (MetricsContract.OwnMetric metric : contract.ownMetrics()) {
            expectedFamilies.add(familyName(metric, accept));
            String p = metric.prometheusName();
            if (metric.isTimer()) {
                expectedFamilies.add(p + "_max");
                expectedSampleNames.addAll(List.of(p + "_bucket", p + "_count", p + "_sum", p + "_max"));
            } else {
                expectedSampleNames.add(p);
            }
        }
        Set<String> ownFamilies = exposition.types().keySet().stream().filter(t -> t.startsWith(OWN_PREFIX))
                .collect(Collectors.toSet());
        assertThat(ownFamilies).isEqualTo(expectedFamilies);
        Set<String> ownSampleNames = exposition.samples(s -> s.name().startsWith(OWN_PREFIX)).stream()
                .map(Sample::name).collect(Collectors.toSet());
        assertThat(ownSampleNames).isEqualTo(expectedSampleNames);
        assertThat(exposition.duplicatedTypes()).isEmpty();
        assertThat(exposition.duplicatedSamples()).isEmpty();
        assertThat(exposition.samples()).allSatisfy(s -> assertThat(exposition.familyOf(s)).as(s.line()).isPresent());
        assertThat(MetricsScrapeSlice.REGISTRATION_FAILURES).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {MetricsScrapeSlice.TEXT_FORMAT, MetricsScrapeSlice.OPENMETRICS_FORMAT})
    @DisplayName("no own sample carries a forbidden label")
    void noForbiddenLabelExported(String accept) throws Exception {
        PrometheusExposition exposition = MetricsScrapeSlice.scrape(environment, accept).exposition();
        assertThat(exposition.samples(s -> s.name().startsWith(OWN_PREFIX)))
                .allSatisfy(s -> assertThat(s.labels().keySet()).as(s.line())
                        .doesNotContainAnyElementsOf(contract.forbiddenLabels()));
    }
}
