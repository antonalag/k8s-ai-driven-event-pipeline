package com.platform.analyzer.infrastructure.config.bean;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Empirical count of the {@code resilience4j.circuitbreaker.*} meters and measurements
 * on a {@code SimpleMeterRegistry} (meters are not Prometheus samples; samples are verified on a real scrape by ApprovedSeriesBudgetScrapeTest), plus labels
 * within the closed sets of the contract and no histogram or percentiles on library meters.
 */
class CircuitBreakerMetricsCountTest {

    private static final Set<String> NAMES = Set.of("aiLanguageModel", "mcpCircuitBreaker", "mutationCircuitBreaker");
    private static final Set<String> STATES =
            Set.of("closed", "open", "half_open", "disabled", "forced_open", "metrics_only");
    private static final Set<String> KINDS = Set.of("successful", "failed", "ignored", "not_permitted");

    private static List<Meter> circuitBreakerMeters(MeterRegistry registry) {
        return registry.getMeters().stream()
                .filter(m -> m.getId().getName().startsWith(MeterLifecycleRecorder.PREFIX)).toList();
    }

    @Test
    void fortyEightMetersSixtySixMeasurementsAndThreeNames() {
        CircuitBreakerContextFixture.runner().run(context -> {
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            assertThat(registry).isInstanceOf(SimpleMeterRegistry.class);
            List<Meter> meters = circuitBreakerMeters(registry);

            assertThat(meters).hasSize(48);
            long measurements = meters.stream()
                    .mapToLong(m -> StreamSupport.stream(m.measure().spliterator(), false).count()).sum();
            assertThat(measurements).isEqualTo(66);
            assertThat(meters.stream().map(m -> m.getId().getTag("name")).collect(Collectors.toSet()))
                    .isEqualTo(NAMES);

            Map<String, Long> perBreaker = meters.stream()
                    .collect(Collectors.groupingBy(m -> m.getId().getTag("name"), Collectors.counting()));
            assertThat(perBreaker).containsOnly(
                    Map.entry("aiLanguageModel", 16L), Map.entry("mcpCircuitBreaker", 16L),
                    Map.entry("mutationCircuitBreaker", 16L));
            assertThat(meters).filteredOn(m -> m instanceof Gauge).hasSize(36);
            assertThat(meters).filteredOn(m -> m instanceof Timer).hasSize(9);
            assertThat(meters).filteredOn(m -> m instanceof Counter).hasSize(3);
        });
    }

    @Test
    void labelsStayWithinTheContractClosedSetsAndCarryNoDynamicValue() {
        CircuitBreakerContextFixture.runner().run(context -> {
            List<Meter> meters = circuitBreakerMeters(context.getBean(MeterRegistry.class));
            Map<String, Set<String>> expectedKeys = Map.of(
                    "resilience4j.circuitbreaker.state", Set.of("name", "state"),
                    "resilience4j.circuitbreaker.buffered.calls", Set.of("name", "kind"),
                    "resilience4j.circuitbreaker.slow.calls", Set.of("name", "kind"),
                    "resilience4j.circuitbreaker.failure.rate", Set.of("name"),
                    "resilience4j.circuitbreaker.slow.call.rate", Set.of("name"),
                    "resilience4j.circuitbreaker.calls", Set.of("name", "kind"),
                    "resilience4j.circuitbreaker.not.permitted.calls", Set.of("name", "kind"));

            assertThat(meters.stream().map(m -> m.getId().getName()).collect(Collectors.toSet()))
                    .isEqualTo(expectedKeys.keySet());
            for (Meter meter : meters) {
                Set<String> keys = meter.getId().getTags().stream().map(Tag::getKey).collect(Collectors.toSet());
                assertThat(keys).as(meter.getId().toString()).isEqualTo(expectedKeys.get(meter.getId().getName()));
                assertThat(NAMES).contains(meter.getId().getTag("name"));
                if (keys.contains("state")) {
                    assertThat(STATES).contains(meter.getId().getTag("state"));
                }
                if (keys.contains("kind")) {
                    assertThat(KINDS).contains(meter.getId().getTag("kind"));
                }
            }
        });
    }

    @Test
    void noHistogramOrPercentilesAreEnabledForLibraryMeters() {
        CircuitBreakerContextFixture.runner().run(context -> {
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            List<Meter> meters = circuitBreakerMeters(registry);

            assertThat(meters).filteredOn(m -> m instanceof Timer).allSatisfy(m -> {
                Timer timer = (Timer) m;
                assertThat(timer.takeSnapshot().histogramCounts()).as(m.getId().toString()).isEmpty();
                assertThat(timer.takeSnapshot().percentileValues()).as(m.getId().toString()).isEmpty();
            });
            assertThat(registry.getMeters()).noneMatch(m -> m.getId().getName().startsWith(MeterLifecycleRecorder.PREFIX)
                    && (m.getId().getName().endsWith(".histogram") || m.getId().getName().endsWith(".percentile")));
        });
    }
}
