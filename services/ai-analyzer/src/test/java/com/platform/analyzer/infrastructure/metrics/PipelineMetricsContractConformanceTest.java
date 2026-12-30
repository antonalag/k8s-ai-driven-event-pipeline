package com.platform.analyzer.infrastructure.metrics;

import com.platform.analyzer.domain.model.enums.AiAnalysisOutcome;
import com.platform.analyzer.domain.model.enums.AiProvider;
import com.platform.analyzer.domain.model.enums.DiscardReason;
import com.platform.analyzer.domain.model.enums.DismissalOutcome;
import com.platform.analyzer.domain.model.enums.FailureClass;
import com.platform.analyzer.domain.model.enums.HandoffEventKind;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.enums.ProcessedOutcome;
import com.platform.analyzer.domain.model.enums.RemediationAction;
import com.platform.analyzer.domain.model.enums.RemediationOutcome;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerAiAnalysisMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerDismissalMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerEventFlowMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerMessagingHandoffMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationVerdictMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every own metric of the approved
 * contract, read with SnakeYAML, against the six real adapters registered with the contract's common tags. All
 * expected names, types, labels, closed sets, limits and buckets come from the contract; only the domain enums used
 * to drive the ports are referenced. Exported Prometheus names are verified on a real HTTP scrape in
 * {@link PipelineMetricsScrapeConformanceTest}.
 */
@DisplayName("Own metrics conform to the approved contract (SimpleMeterRegistry)")
class PipelineMetricsContractConformanceTest {

    private static final String OWN_PREFIX = "pipeline.";

    private final MetricsContract contract = MetricsContract.load();
    private SimpleMeterRegistry registry;
    private MicrometerEventFlowMetrics eventFlow;
    private MicrometerAiAnalysisMetrics ai;
    private MicrometerRemediationMetrics remediations;
    private MicrometerDismissalMetrics dismissals;
    private MicrometerMessagingHandoffMetrics handoff;
    private MicrometerRemediationVerdictMetrics verdict;

    @BeforeEach
    void registerAdapters() {
        registry = new SimpleMeterRegistry();
        contract.commonTags().forEach((k, v) -> registry.config().commonTags(k, v));
        eventFlow = new MicrometerEventFlowMetrics(registry);
        ai = new MicrometerAiAnalysisMetrics(registry);
        remediations = new MicrometerRemediationMetrics(registry);
        dismissals = new MicrometerDismissalMetrics(registry);
        handoff = new MicrometerMessagingHandoffMetrics(registry);
        verdict = new MicrometerRemediationVerdictMetrics(registry);
    }

    /**
     * Own meters, without the {@code <timer>.histogram} gauges that {@link SimpleMeterRegistry} derives from the
     * service-level objectives of a Timer (tag {@code le}); they are not exported by Prometheus (checked on the scrape)
     * and are verified separately in {@link #derivedHistogramGaugesAreOnlyTheTimerBuckets()}.
     */
    private List<Meter> ownMeters() {
        return registry.getMeters().stream().filter(m -> m.getId().getName().startsWith(OWN_PREFIX))
                .filter(m -> !isDerivedHistogramGauge(m)).toList();
    }

    private boolean isDerivedHistogramGauge(Meter m) {
        return m.getId().getName().endsWith(".histogram") && m.getId().getTag("le") != null
                && contract.ownMetrics().stream().anyMatch(metric -> metric.isTimer()
                        && m.getId().getName().equals(metric.name() + ".histogram"));
    }

    @Test
    @DisplayName("SimpleMeterRegistry derives one histogram gauge per timer combination and contract bucket, nothing else")
    void derivedHistogramGaugesAreOnlyTheTimerBuckets() {
        List<Meter> derived = registry.getMeters().stream().filter(this::isDerivedHistogramGauge).toList();
        int expected = contract.ownMetrics().stream().filter(MetricsContract.OwnMetric::isTimer)
                .mapToInt(t -> t.allowedCombinations() * t.histogramBucketsSeconds().size()).sum();
        assertThat(derived).hasSize(expected);
        for (MetricsContract.OwnMetric timer : contract.ownMetrics().stream()
                .filter(MetricsContract.OwnMetric::isTimer).toList()) {
            Set<Double> les = derived.stream().filter(m -> m.getId().getName().startsWith(timer.name()))
                    .map(m -> Double.parseDouble(m.getId().getTag("le"))).collect(Collectors.toSet());
            assertThat(les).isEqualTo(new HashSet<>(timer.histogramBucketsSeconds()));
        }
    }

    private static final Pattern SEMVER = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)");

    private static int compareVersions(String a, String b) {
        Matcher x = SEMVER.matcher(a);
        Matcher y = SEMVER.matcher(b);
        if (!x.matches() || !y.matches()) {
            throw new AssertionError("not a semantic version: " + (x.matches() ? b : a));
        }
        for (int g = 1; g <= 3; g++) {
            int c = Integer.compare(Integer.parseInt(x.group(g)), Integer.parseInt(y.group(g)));
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    private List<Meter> meters(String name) {
        return registry.getMeters().stream().filter(m -> m.getId().getName().equals(name)).toList();
    }

    @Test
    @DisplayName("the contract is an approved, binding 1.x release (1.1 or later) with a consistent history and the eight own metrics")
    void contractIsTheApprovedOne() {
        assertThat(contract.status()).isEqualTo("approved");
        Matcher version = SEMVER.matcher(contract.version());
        assertThat(version.matches()).as("semantic version %s", contract.version()).isTrue();
        assertThat(Integer.parseInt(version.group(1))).as("major version").isEqualTo(1);
        assertThat(Integer.parseInt(version.group(2))).as("minor version (framework metrics exist since 1.1)")
                .isGreaterThanOrEqualTo(1);
        assertThat(contract.approvedOn()).as("approvedOn").isNotNull();
        assertThat(contract.normativeFrom()).as("normativeFrom").isNotNull()
                .isAfterOrEqualTo(contract.approvedOn());
        assertThat(contract.approvedBy()).as("approvedBy").isNotBlank();
        List<String> history = contract.historyVersions();
        assertThat(history).as("history").isNotEmpty().doesNotHaveDuplicates();
        assertThat(history.get(history.size() - 1)).as("last history entry").isEqualTo(contract.version());
        assertThat(history).as("history versions strictly increasing")
                .isSortedAccordingTo(PipelineMetricsContractConformanceTest::compareVersions);
        assertThat(contract.versioningCategories()).contains("patch", "minor", "major");
        assertThat(contract.ownMetrics()).hasSize(8);
        assertThat(contract.ownMetrics()).extracting(MetricsContract.OwnMetric::name)
                .contains("pipeline.remediation.verdict.persistence.failures")
                .doesNotHaveDuplicates();
        assertThat(contract.commonTags()).containsOnlyKeys("application");
    }

    @Test
    @DisplayName("the registered own metrics are exactly the contract metrics: none missing, none unexpected")
    void noMissingAndNoUnexpectedOwnMetric() {
        Set<String> registered = ownMeters().stream().map(m -> m.getId().getName()).collect(Collectors.toSet());
        Set<String> declared = contract.ownMetrics().stream().map(MetricsContract.OwnMetric::name)
                .collect(Collectors.toSet());
        assertThat(registered).isEqualTo(declared);
    }

    @Test
    @DisplayName("types, label keys, closed sets and maxLabelCombinations match the contract for every metric")
    void typesLabelsClosedSetsAndCombinations() {
        Set<String> common = contract.commonTags().keySet();
        for (MetricsContract.OwnMetric metric : contract.ownMetrics()) {
            List<Meter> meters = meters(metric.name());
            assertThat(meters).as(metric.name()).isNotEmpty();
            Class<?> expectedType = metric.isTimer() ? Timer.class : Counter.class;
            assertThat(metric.isTimer() || metric.isCounter()).as(metric.name() + " type " + metric.type()).isTrue();
            meters.forEach(m -> assertThat(m).as(metric.name()).isInstanceOf(expectedType));

            Set<String> expectedKeys = new LinkedHashSet<>(metric.labels().keySet());
            expectedKeys.addAll(common);
            for (Meter m : meters) {
                Set<String> keys = m.getId().getTags().stream().map(Tag::getKey).collect(Collectors.toSet());
                assertThat(keys).as(m.getId().toString()).isEqualTo(expectedKeys);
                contract.commonTags().forEach((k, v) -> assertThat(m.getId().getTag(k)).as(k).isEqualTo(v));
            }
            for (Map.Entry<String, List<String>> label : metric.labels().entrySet()) {
                Set<String> values = meters.stream().map(m -> m.getId().getTag(label.getKey()))
                        .collect(Collectors.toSet());
                assertThat(values).as(metric.name() + "." + label.getKey())
                        .isEqualTo(new HashSet<>(label.getValue()));
            }
            // one meter per allowed combination (pre-registration), never above the declared limits
            Set<List<String>> combinations = meters.stream()
                    .map(m -> metric.labels().keySet().stream().map(k -> m.getId().getTag(k)).toList())
                    .collect(Collectors.toSet());
            assertThat(meters).as(metric.name() + " meters").hasSize(combinations.size());
            assertThat(combinations).as(metric.name() + " combinations").hasSize(metric.allowedCombinations());
            assertThat(combinations.size()).as(metric.name()).isLessThanOrEqualTo(metric.maxLabelCombinations());
            assertThat(metric.maxLabelCombinations()).isLessThanOrEqualTo(contract.maxLabelCombinationsPerMetric());
        }
    }

    @Test
    @DisplayName("no own metric uses a forbidden label")
    void noForbiddenLabel() {
        assertThat(contract.forbiddenLabels()).isNotEmpty();
        for (Meter m : ownMeters()) {
            m.getId().getTags().forEach(t -> assertThat(contract.forbiddenLabels()).as(m.getId().toString())
                    .doesNotContain(t.getKey()));
        }
        for (MetricsContract.OwnMetric metric : contract.ownMetrics()) {
            assertThat(contract.forbiddenLabels()).as(metric.name()).doesNotContainAnyElementsOf(metric.labels().keySet());
        }
    }

    @Test
    @DisplayName("counters declare no Micrometer base unit (the contract unit is descriptive)")
    void countersHaveNoBaseUnit() {
        for (MetricsContract.OwnMetric metric : contract.ownMetrics()) {
            if (metric.isCounter()) {
                meters(metric.name()).forEach(m -> assertThat(m.getId().getBaseUnit()).as(metric.name()).isNull());
            }
        }
    }

    @Test
    @DisplayName("timers have exactly the contract buckets as service-level objectives and no percentiles")
    void timerBucketsAreTheContractBuckets() {
        List<MetricsContract.OwnMetric> timers = contract.ownMetrics().stream()
                .filter(MetricsContract.OwnMetric::isTimer).toList();
        assertThat(timers).isNotEmpty();
        for (MetricsContract.OwnMetric metric : timers) {
            assertThat(metric.unit()).isEqualTo("seconds");
            for (Meter m : meters(metric.name())) {
                HistogramSnapshot snapshot = ((Timer) m).takeSnapshot();
                List<Double> buckets = Arrays.stream(snapshot.histogramCounts())
                        .map(c -> c.bucket(TimeUnit.SECONDS)).toList();
                assertThat(buckets).as(m.getId().toString()).isEqualTo(metric.histogramBucketsSeconds());
                assertThat(snapshot.percentileValues()).as(m.getId().toString()).isEmpty();
            }
        }
    }

    @Test
    @DisplayName("driving every port with every value, null and invalid durations creates no meter outside the contract")
    void noCombinationOutsideTheContract() {
        Set<Meter.Id> before = ownMeters().stream().map(Meter::getId).collect(Collectors.toSet());
        List<Runnable> calls = new ArrayList<>();
        for (PodPhase p : withNull(PodPhase.values())) {
            calls.add(() -> eventFlow.received(p));
        }
        for (ProcessedOutcome o : withNull(ProcessedOutcome.values())) {
            calls.add(() -> eventFlow.processed(o));
        }
        for (DiscardReason r : withNull(DiscardReason.values())) {
            calls.add(() -> eventFlow.discarded(r));
        }
        for (AiProvider p : withNull(AiProvider.values())) {
            for (AiAnalysisOutcome o : withNull(AiAnalysisOutcome.values())) {
                for (Duration d : Arrays.asList(Duration.ofMillis(1500), Duration.ZERO, Duration.ofSeconds(-1), null)) {
                    calls.add(() -> ai.record(p, o, d));
                }
            }
        }
        for (RemediationAction a : withNull(RemediationAction.values())) {
            for (RemediationOutcome o : withNull(RemediationOutcome.values())) {
                calls.add(() -> remediations.record(a, o));
            }
        }
        for (DismissalOutcome o : withNull(DismissalOutcome.values())) {
            calls.add(() -> dismissals.record(o));
        }
        for (HandoffEventKind k : withNull(HandoffEventKind.values())) {
            calls.add(() -> handoff.failure(k));
        }
        // the remediation-verdict adapter is used as is; only the values of its closed set are passed
        for (FailureClass f : FailureClass.values()) {
            calls.add(() -> verdict.recordHealthyVerdictPersistenceFailure(f));
        }
        calls.forEach(Runnable::run);

        Set<Meter.Id> after = ownMeters().stream().map(Meter::getId).collect(Collectors.toSet());
        assertThat(after).isEqualTo(before);
        // the values recorded are still inside the closed sets (checked again after recording)
        typesLabelsClosedSetsAndCombinations();
    }

    @SafeVarargs
    private static <T> List<T> withNull(T... values) {
        List<T> list = new ArrayList<>(Arrays.asList(values));
        list.add(null);
        return list;
    }

    @Test
    @DisplayName("the contract buckets are strictly increasing and positive")
    void contractBucketsAreWellFormed() {
        for (MetricsContract.OwnMetric metric : contract.ownMetrics()) {
            List<Double> buckets = metric.histogramBucketsSeconds();
            for (int i = 0; i < buckets.size(); i++) {
                assertThat(buckets.get(i)).isPositive();
                if (i > 0) {
                    assertThat(buckets.get(i)).isGreaterThan(buckets.get(i - 1));
                }
            }
            assertThat(metric.isTimer()).as(metric.name()).isEqualTo(!buckets.isEmpty());
        }
    }
}
