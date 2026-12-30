package com.platform.analyzer.infrastructure.adapter.outbound.metrics;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.1: real Prometheus names of the own metrics, read from
 * {@link PrometheusMeterRegistry#scrape()} with the application's common tag, before any flow is instrumented.
 */
class OwnMetricsPrometheusScrapeTest {

    private static final Pattern SAMPLE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)\\{([^}]*)}\\s+(\\S+)$");

    private static List<String> samples;

    @BeforeAll
    static void scrape() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        // Same common tag as management.metrics.tags.application in application.properties
        registry.config().commonTags("application", "ai-analyzer");
        new MicrometerEventFlowMetrics(registry);
        new MicrometerAiAnalysisMetrics(registry);
        new MicrometerRemediationMetrics(registry);
        new MicrometerDismissalMetrics(registry);
        new MicrometerMessagingHandoffMetrics(registry);
        new MicrometerRemediationVerdictMetrics(registry);
        samples = registry.scrape().lines().filter(l -> !l.isBlank() && !l.startsWith("#")).toList();
    }

    private static Map<String, Long> samplesPerName() {
        Map<String, Long> perName = new TreeMap<>();
        for (String line : samples) {
            Matcher m = SAMPLE.matcher(line);
            assertThat(m.matches()).as(line).isTrue();
            perName.merge(m.group(1), 1L, Long::sum);
        }
        return perName;
    }

    @Test
    void exportsExactlyTheContractNamesWithTheExpectedSampleCounts() {
        assertThat(samplesPerName()).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("pipeline_events_received_total", 5L),
                Map.entry("pipeline_events_processed_total", 3L),
                Map.entry("pipeline_events_discarded_total", 3L),
                Map.entry("pipeline_ai_analysis_duration_seconds_bucket", 36L),
                Map.entry("pipeline_ai_analysis_duration_seconds_count", 6L),
                Map.entry("pipeline_ai_analysis_duration_seconds_sum", 6L),
                Map.entry("pipeline_ai_analysis_duration_seconds_max", 6L),
                Map.entry("pipeline_remediations_total", 16L),
                Map.entry("pipeline_dismissals_total", 4L),
                Map.entry("pipeline_messaging_handoff_failures_total", 2L),
                Map.entry("pipeline_remediation_verdict_persistence_failures_total", 3L)));
    }

    @Test
    void eightySevenNewSamplesAllAtZeroPlusTheThreeExistingOnes() {
        long newSamples = samples.stream()
                .filter(l -> !l.startsWith("pipeline_remediation_verdict_persistence_failures_total")).count();
        assertThat(newSamples).isEqualTo(87);
        assertThat(samples).hasSize(90);
        samples.forEach(l -> assertThat(Double.parseDouble(l.substring(l.lastIndexOf(' ') + 1))).as(l).isZero());
    }

    @Test
    void timerBucketsAreExactlyTheServiceLevelObjectivesPlusInf() {
        List<String> les = samples.stream()
                .filter(l -> l.startsWith("pipeline_ai_analysis_duration_seconds_bucket")
                        && l.contains("provider=\"ollama\"") && l.contains("outcome=\"success\""))
                .map(l -> l.replaceAll(".*le=\"([^\"]+)\".*", "$1"))
                .toList();
        assertThat(les).containsExactly("1.0", "5.0", "10.0", "30.0", "60.0", "+Inf");
    }

    @Test
    void everySampleCarriesTheCommonTagExactlyOnce() {
        samples.forEach(l -> {
            assertThat(l.split("application=\"ai-analyzer\"", -1)).as(l).hasSize(2);
            assertThat(l.split("application=", -1)).as(l).hasSize(2);
        });
    }

    @Test
    void noUnitSuffixOnCountersAndNoCreatedSamples() {
        assertThat(samples).noneMatch(l -> l.contains("_created"));
        assertThat(samples).noneMatch(l -> l.startsWith("pipeline_events_received_deliveries")
                || l.startsWith("pipeline_events_processed_events")
                || l.startsWith("pipeline_events_discarded_deliveries")
                || l.startsWith("pipeline_remediations_operations")
                || l.startsWith("pipeline_dismissals_operations")
                || l.startsWith("pipeline_messaging_handoff_failures_hand"));
    }

    @Test
    void labelValuesStayWithinTheClosedSets() {
        Map<String, List<String>> allowed = Map.of(
                "status", List.of("Failed", "Pending", "Unknown", "Running", "Succeeded"),
                "outcome", List.of("analyzed", "degraded", "resolved", "success", "error", "fallback",
                        "failure", "circuit_open", "rejected", "dismissed", "not_found", "already_resolved"),
                "reason", List.of("not_actionable", "cooldown", "analysis_failed"),
                "provider", List.of("ollama", "byok"),
                "action", List.of("restart_deployment", "scale_deployment", "fix_container_image", "unsupported"),
                "event_kind", List.of("analysis_verdict", "lifecycle_change"),
                "failure_class", List.of("transient", "permanent", "collision"),
                "application", List.of("ai-analyzer"));
        Pattern label = Pattern.compile("([a-z_]+)=\"([^\"]*)\"");
        for (String line : samples) {
            Matcher m = label.matcher(line.substring(line.indexOf('{') + 1, line.lastIndexOf('}')));
            while (m.find()) {
                if (m.group(1).equals("le")) {
                    continue;
                }
                assertThat(allowed).as(line).containsKey(m.group(1));
                assertThat(allowed.get(m.group(1))).as(line).contains(m.group(2));
            }
        }
    }
}
