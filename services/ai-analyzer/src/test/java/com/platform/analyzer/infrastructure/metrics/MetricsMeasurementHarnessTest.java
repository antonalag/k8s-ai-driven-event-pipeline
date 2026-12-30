package com.platform.analyzer.infrastructure.metrics;

import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.domain.port.outbound.AiAnalysisRepositoryPort;
import com.platform.analyzer.domain.port.outbound.AnalysisLifecycleRepositoryPort;
import com.platform.analyzer.domain.service.PodAnalyzerService;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AiAnalysisStorageConsumer;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisLifecycleConsumer;
import com.platform.analyzer.infrastructure.adapter.inbound.messaging.PodEventConsumer;
import com.platform.analyzer.infrastructure.adapter.outbound.messaging.KafkaMessagingAdapter;
import com.platform.analyzer.infrastructure.config.bean.KafkaErrorHandlerConfig;
import com.platform.analyzer.infrastructure.config.jackson.JacksonMixinConfig;
import com.platform.analyzer.infrastructure.metrics.PrometheusExposition.Sample;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.metrics.JvmMetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.KafkaMetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.LogbackMetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.SystemMetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.startup.StartupTimeMetricsListenerAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.task.TaskExecutorMetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.web.tomcat.TomcatMetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.web.servlet.WebMvcObservationAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.ContainerTestUtils;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * pipeline-observability 20.2.8/20.2.9: measurement harness with the embedded broker of {@code spring-kafka-test}
 * (3 partitions per topic, as on the Compose stack), the three real listeners ({@link PodEventConsumer},
 * {@link AiAnalysisStorageConsumer}, {@link AnalysisLifecycleConsumer}), the real producer adapter
 * ({@link KafkaMessagingAdapter}), {@link KafkaErrorHandlerConfig} (not modified, no DLQ instrumentation), the own and
 * Resilience4j meters of {@link MetricsScrapeSlice}, and the JVM, system, logback, Tomcat, executor, startup, HTTP
 * observation and Kafka client metrics auto-configurations. Persistence ports and the analyzer service are mocks;
 * no {@code MeterFilter} is added.
 *
 * <p>Procedure: wait until the three consumers have their partitions; scrape (both formats); send three
 * {@code Succeeded} pod events (HEALTHY verdict path: one producer send per event, consumed by the two
 * {@code ai-analysis-events} groups); wait at least two refresh cycles of Micrometer's {@code KafkaMetrics} (60 s each)
 * after the last consumer start; scrape again (stable); stop the lifecycle container and scrape (consumer stopped).
 * Before the stable scrape one GET to an unmapped path of the application port produces the HTTP family (no
 * controller in the slice; GET only). Raw scrapes and a summary are written to {@code build/metrics-measurement/}.
 * On the stable scrape, in each format, every approved {@code seriesBudget} and {@code empiricalCount} of contract
 * 1.1.0 is asserted, every VERIFIED entry and every {@code verifiedNames} entry must be present, and no family may be
 * duplicated or matched by two entries; {@code null} budgets are recorded, not asserted (Requirement 13.2).
 */
@Tag("measurement")
@SpringBootTest(classes = MetricsMeasurementHarnessTest.Harness.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
                "spring.kafka.listener.auto-startup=true",
                "platform.messaging.type=kafka"})
@EmbeddedKafka(partitions = 3, topics = {"k8s-pod-events", "ai-analysis-events"})
@AutoConfigureObservability(tracing = false)
@DisplayName("Metrics measurement harness, embedded Kafka (20.2.8 / 20.2.9)")
class MetricsMeasurementHarnessTest {

    /** Two refresh cycles of Micrometer KafkaMetrics (REFRESH_INTERVAL 60 s in micrometer-core 1.15.11) plus margin. */
    static final Duration STABLE_AFTER_CONSUMER_START = Duration.ofSeconds(130);

    @Configuration(proxyBeanMethods = false)
    @Import({MetricsScrapeSlice.class, PodEventConsumer.class, AiAnalysisStorageConsumer.class,
            AnalysisLifecycleConsumer.class, KafkaMessagingAdapter.class, KafkaErrorHandlerConfig.class,
            JacksonMixinConfig.class})
    @ImportAutoConfiguration({KafkaAutoConfiguration.class, KafkaMetricsAutoConfiguration.class,
            JvmMetricsAutoConfiguration.class, SystemMetricsAutoConfiguration.class,
            LogbackMetricsAutoConfiguration.class, TomcatMetricsAutoConfiguration.class,
            TaskExecutionAutoConfiguration.class, TaskExecutorMetricsAutoConfiguration.class,
            StartupTimeMetricsListenerAutoConfiguration.class, ObservationAutoConfiguration.class,
            WebMvcObservationAutoConfiguration.class})
    static class Harness {
    }

    @MockitoBean
    private PodAnalyzerService analyzerService;
    @MockitoBean
    private AiAnalysisRepositoryPort analysisRepository;
    @MockitoBean
    private AnalysisLifecycleRepositoryPort lifecycleRepository;

    @Autowired
    private Environment environment;
    @Autowired
    private KafkaListenerEndpointRegistry listenerRegistry;
    @Autowired
    private KafkaTemplate<Object, Object> kafkaTemplate;

    private final MetricsContract contract = MetricsContract.load();
    private final List<String> summary = new ArrayList<>();

    @Test
    @DisplayName("initial, stable (>= 2 KafkaMetrics refresh cycles) and consumer-stopped scrapes")
    void measure() throws Exception {
        Path dir = Path.of(System.getProperty("pipeline.metrics.measurement.dir", "build/metrics-measurement"));
        Files.createDirectories(dir);
        line("environment: embedded Kafka (spring-kafka-test), JVM " + System.getProperty("java.vm.name") + " "
                + Runtime.version() + ", GC " + ManagementFactory.getGarbageCollectorMXBeans().stream()
                .map(gc -> gc.getName()).collect(Collectors.joining(", "))
                + ", availableProcessors " + Runtime.getRuntime().availableProcessors()
                + ", maxMemory " + Runtime.getRuntime().maxMemory() / (1024 * 1024) + " MiB");
        line("contract: " + contract.path() + " v" + contract.version());

        Collection3 containers = containers();
        for (MessageListenerContainer container : containers.all()) {
            ContainerTestUtils.waitForAssignment(container, 3);
        }
        Instant consumersAssigned = Instant.now();
        line("consumers assigned (3 partitions each): " + consumersAssigned);
        scrape(dir, "initial");

        for (int i = 0; i < 3; i++) {
            kafkaTemplate.send("k8s-pod-events", "pod-" + i,
                    new KubernetesEvent("measure-" + i + "-7d9f8b-xkp2q", "default", PodPhase.Succeeded,
                            Instant.now())).get(30, TimeUnit.SECONDS);
        }
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            PrometheusExposition e = MetricsScrapeSlice.scrape(environment, MetricsScrapeSlice.TEXT_FORMAT)
                    .exposition();
            assertThat(e.samples(s -> s.name().equals("pipeline_events_processed_total")
                    && "resolved".equals(s.labels().get("outcome")) && s.value().startsWith("3"))).hasSize(1);
            assertThat(e.samples(s -> s.name().equals("spring_kafka_listener_seconds_count"))).hasSize(3);
        });
        line("three Succeeded events processed (HEALTHY verdict published, consumed by both analysis groups): "
                + Instant.now());

        HttpResponse<Void> unmapped = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(
                "http://localhost:" + environment.getProperty("local.server.port") + "/api/v1/not-mapped")).GET()
                .build(), HttpResponse.BodyHandlers.discarding());
        line("GET /api/v1/not-mapped on the application port: " + unmapped.statusCode());

        Duration remaining = Duration.between(Instant.now(), consumersAssigned.plus(STABLE_AFTER_CONSUMER_START));
        if (!remaining.isNegative()) {
            Thread.sleep(remaining.toMillis());
        }
        Map<String, PrometheusExposition> stableByFormat = scrapeFormats(dir, "stable");
        PrometheusExposition stable = stableByFormat.get(MetricsScrapeSlice.TEXT_FORMAT);

        MessageListenerContainer lifecycle = containers.byGroup("ai-lifecycle-group");
        lifecycle.stop();
        await().atMost(Duration.ofSeconds(60)).until(() -> !lifecycle.isRunning());
        line("lifecycle container stopped: " + Instant.now());
        PrometheusExposition stopped = scrapeFormats(dir, "consumer-stopped").get(MetricsScrapeSlice.TEXT_FORMAT);

        line("registration failures: " + MetricsScrapeSlice.REGISTRATION_FAILURES.size()
                + (MetricsScrapeSlice.REGISTRATION_FAILURES.isEmpty() ? ""
                : " " + MetricsScrapeSlice.REGISTRATION_FAILURES.stream().limit(20).toList()));
        Files.write(dir.resolve("embedded-summary.txt"), summary, StandardCharsets.UTF_8);

        // contract 1.1.0, per exposition format, on the stable scrape
        for (Map.Entry<String, PrometheusExposition> byFormat : stableByFormat.entrySet()) {
            Map<String, Integer> counts = FrameworkContractAssertions.assertApprovedBudgets(contract,
                    byFormat.getValue(), byFormat.getKey());
            line("stable " + byFormat.getKey() + " samples per contract entry: " + counts);
            FrameworkContractAssertions.assertVerifiedAvailability(contract, byFormat.getValue(), byFormat.getKey(),
                    e -> true);
            FrameworkContractAssertions.assertNoDuplicatesAndNoOverlap(contract, byFormat.getValue(),
                    byFormat.getKey());
        }
        Files.write(dir.resolve("embedded-summary.txt"), summary, StandardCharsets.UTF_8);
        int declaredOwn = contract.ownMetrics().stream().mapToInt(MetricsContract.OwnMetric::expectedSeries).sum();
        assertThat(stable.samples(s -> s.name().startsWith("pipeline_"))).hasSize(declaredOwn);
        // structural facts the measurement relies on (recorded, they are not budgets)
        assertThat(clientIds(stable, "kafka_consumer_")).hasSize(3);
        assertThat(clientIds(stopped, "kafka_consumer_")).hasSize(2);
    }

    private record Collection3(List<MessageListenerContainer> all) {
        MessageListenerContainer byGroup(String group) {
            return all.stream().filter(c -> group.equals(c.getGroupId())).findFirst().orElseThrow();
        }
    }

    private Collection3 containers() {
        List<MessageListenerContainer> all = new ArrayList<>(listenerRegistry.getAllListenerContainers());
        assertThat(all).extracting(MessageListenerContainer::getGroupId)
                .containsExactlyInAnyOrder("ai-analyzer-group", "ai-storage-group", "ai-lifecycle-group");
        return new Collection3(all);
    }

    private static Set<String> clientIds(PrometheusExposition e, String prefix) {
        return e.samples(s -> s.name().startsWith(prefix) && s.labels().containsKey("client_id")).stream()
                .map(s -> s.labels().get("client_id")).collect(Collectors.toCollection(TreeSet::new));
    }

    private PrometheusExposition scrape(Path dir, String phase) throws Exception {
        return scrapeFormats(dir, phase).get(MetricsScrapeSlice.TEXT_FORMAT);
    }

    private Map<String, PrometheusExposition> scrapeFormats(Path dir, String phase) throws Exception {
        Map<String, PrometheusExposition> byFormat = new LinkedHashMap<>();
        for (String accept : List.of(MetricsScrapeSlice.TEXT_FORMAT, MetricsScrapeSlice.OPENMETRICS_FORMAT)) {
            MetricsScrapeSlice.Scrape scrape = MetricsScrapeSlice.scrape(environment, accept);
            String format = accept.startsWith("text/plain") ? "text" : "openmetrics";
            Files.writeString(dir.resolve("embedded-" + phase + "-" + format + ".txt"), scrape.exposition().body(),
                    StandardCharsets.UTF_8);
            PrometheusExposition e = scrape.exposition();
            line(String.format("%s %s at %s (uptime %d ms): %d samples, %d families, content-type %s", phase,
                    format, Instant.now(), ManagementFactory.getRuntimeMXBean().getUptime(), e.samples().size(),
                    e.types().size(), scrape.contentType()));
            line("  consumer client_ids " + clientIds(e, "kafka_consumer_") + ", producer client_ids "
                    + clientIds(e, "kafka_producer_") + ", samples with topic label "
                    + e.samples(s -> s.name().startsWith("kafka_") && s.labels().containsKey("topic")).size()
                    + ", with partition label "
                    + e.samples(s -> s.name().startsWith("kafka_") && s.labels().containsKey("partition")).size());
            List<Sample> lag = e.samples(s -> s.name().startsWith("kafka_consumer_fetch_manager_records_l"));
            line("  lag/lead names " + lag.stream().map(Sample::name).collect(Collectors.toCollection(TreeSet::new)));
            byFormat.put(accept, e);
        }
        return byFormat;
    }

    private void line(String text) throws IOException {
        summary.add(text);
        System.out.println("[measurement] " + text);
    }
}
