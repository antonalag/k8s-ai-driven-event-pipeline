package com.platform.analyzer.infrastructure.config;

import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationVerdictMetrics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.health.HealthContributorAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.health.HealthEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.prometheus.PrometheusMetricsExportAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.servlet.ServletManagementContextAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 20.1.3 (spec pipeline-observability): Actuator runs on its own management port, exposes only
 * {@code health} and {@code prometheus} there, and the application port serves no Actuator endpoint.
 *
 * <p>Minimal context: web server, MVC, Actuator endpoints, management context and metrics export only; no Kafka,
 * no OpenSearch, no component scan. The only application bean is {@link MicrometerRemediationVerdictMetrics}, to
 * verify that the pre-existing metric is exported unchanged. {@code @AutoConfigureObservability} is required because
 * {@code @SpringBootTest} disables metrics export otherwise. The test framework randomizes both ports, so the
 * configured values (8083, {@code ${SERVER_PORT:8082}}) are asserted on {@code application.properties}; the real
 * ports are verified on the Compose stack.
 */
@SpringBootTest(classes = ActuatorManagementExposureTest.Slice.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability(tracing = false)
@DisplayName("Actuator management port and Prometheus exposure (task 20.1.3)")
class ActuatorManagementExposureTest {

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            ErrorMvcAutoConfiguration.class,
            EndpointAutoConfiguration.class,
            WebEndpointAutoConfiguration.class,
            ManagementContextAutoConfiguration.class,
            ServletManagementContextAutoConfiguration.class,
            HealthContributorAutoConfiguration.class,
            HealthEndpointAutoConfiguration.class,
            MetricsAutoConfiguration.class,
            CompositeMeterRegistryAutoConfiguration.class,
            SimpleMetricsExportAutoConfiguration.class,
            PrometheusMetricsExportAutoConfiguration.class})
    @Import(MicrometerRemediationVerdictMetrics.class)
    static class Slice {
    }

    private static final String VERDICT_METRIC = "pipeline_remediation_verdict_persistence_failures_total";

    @LocalServerPort
    private int serverPort;

    @Autowired
    private Environment environment;

    private final HttpClient http = HttpClient.newHttpClient();

    private record Response(int status, String body) {
    }

    private Response get(int port, String path) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body());
    }

    private int managementPort() {
        Integer port = environment.getProperty("local.management.port", Integer.class);
        assertThat(port).as("a separate management server is running").isNotNull();
        assertThat(port).as("management port differs from the application port").isNotEqualTo(serverPort);
        return port;
    }

    @Test
    @DisplayName("application.properties: management port 8083, only health and prometheus, common tag, app port 8082")
    void configuredValues() throws IOException {
        Properties properties = PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties"));
        assertThat(properties.getProperty("management.server.port")).isEqualTo("8083");
        assertThat(properties.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,prometheus");
        assertThat(properties.getProperty("management.metrics.tags.application")).isEqualTo("ai-analyzer");
        assertThat(properties.getProperty("server.port")).isEqualTo("${SERVER_PORT:8082}");
    }

    @Test
    @DisplayName("management port: /actuator/prometheus and /actuator/health return 200")
    void managementPortServesHealthAndPrometheus() throws Exception {
        int port = managementPort();
        assertThat(get(port, "/actuator/prometheus").status()).isEqualTo(200);
        assertThat(get(port, "/actuator/health").status()).isEqualTo(200);
    }

    @Test
    @DisplayName("application port: /actuator/health and /actuator/prometheus return 404")
    void applicationPortServesNoActuatorEndpoint() throws Exception {
        managementPort();
        assertThat(get(serverPort, "/actuator/health").status()).isEqualTo(404);
        assertThat(get(serverPort, "/actuator/prometheus").status()).isEqualTo(404);
    }

    @Test
    @DisplayName("existing verdict persistence metric is exported with its three failure_class values and one application tag")
    void existingMetricExported() throws Exception {
        Response response = get(managementPort(), "/actuator/prometheus");
        assertThat(response.status()).isEqualTo(200);
        List<String> samples = response.body().lines().filter(line -> line.startsWith(VERDICT_METRIC + "{")).toList();
        for (String failureClass : List.of("transient", "permanent", "collision")) {
            assertThat(samples)
                    .as("sample for failure_class=%s", failureClass)
                    .anySatisfy(line -> assertThat(line)
                            .contains("failure_class=\"" + failureClass + "\"")
                            .contains("application=\"ai-analyzer\""));
        }
        assertThat(samples).allSatisfy(line ->
                assertThat(line.split("application=", -1)).as("one application label: %s", line).hasSize(2));
    }
}
