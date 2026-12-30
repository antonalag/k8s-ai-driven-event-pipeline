package com.platform.analyzer.infrastructure.metrics;

import com.platform.analyzer.domain.port.outbound.AiLanguageModelPort;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerAiAnalysisMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerDismissalMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerEventFlowMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerMessagingHandoffMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerRemediationVerdictMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.resilience.CircuitBreakerStateAdapter;
import com.platform.analyzer.infrastructure.config.bean.CircuitBreakerMetricsConfig;
import com.platform.analyzer.infrastructure.config.bean.McpResilienceConfig;
import com.platform.analyzer.infrastructure.config.bean.MutationResilienceConfig;
import com.platform.analyzer.infrastructure.config.bean.ResilienceConfig;
import com.platform.analyzer.infrastructure.config.properties.McpProperties;
import com.platform.analyzer.infrastructure.config.properties.PlatformProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.health.HealthContributorAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.health.HealthEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.JvmMetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.boot.actuate.autoconfigure.metrics.SystemMetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.prometheus.PrometheusMetricsExportAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.servlet.ServletManagementContextAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * pipeline-observability 20.2.7/20.2.8: Spring slice that serves the real {@code /actuator/prometheus} on its own
 * management port (pattern of {@code ActuatorManagementExposureTest}), with {@code application.properties} loaded
 * (common tag {@code application}), the six own-metric adapters, the three resilience configurations,
 * {@link CircuitBreakerMetricsConfig} and {@link CircuitBreakerStateAdapter}. No Kafka, no OpenSearch, no component
 * scan. Besides the own and Resilience4j meters it exports the JVM, process and system binders (contract 1.1.0
 * entries {@code jvm.*}, {@code process.*}, {@code system.*}); no Kafka, HTTP-observation or other binder.
 * Every Micrometer registration failure is recorded (Prometheus 1.x rejects, without throwing, a meter whose name is
 * already registered with other tag keys).
 */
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
        PrometheusMetricsExportAutoConfiguration.class,
        JvmMetricsAutoConfiguration.class,
        SystemMetricsAutoConfiguration.class,
        ValidationAutoConfiguration.class})
@EnableConfigurationProperties({PlatformProperties.class, McpProperties.class})
@Import({MicrometerEventFlowMetrics.class, MicrometerAiAnalysisMetrics.class, MicrometerRemediationMetrics.class,
        MicrometerDismissalMetrics.class, MicrometerMessagingHandoffMetrics.class,
        MicrometerRemediationVerdictMetrics.class,
        ResilienceConfig.class, McpResilienceConfig.class, MutationResilienceConfig.class,
        CircuitBreakerMetricsConfig.class, CircuitBreakerStateAdapter.class})
public class MetricsScrapeSlice {

    /** Accept header of the Prometheus text exposition format 0.0.4. */
    public static final String TEXT_FORMAT = "text/plain;version=0.0.4;charset=utf-8";
    /** Accept header of the OpenMetrics 1.0.0 exposition format. */
    public static final String OPENMETRICS_FORMAT = "application/openmetrics-text;version=1.0.0;charset=utf-8";

    /** Registration failures observed on the meter registry of the context. */
    public static final List<String> REGISTRATION_FAILURES = new CopyOnWriteArrayList<>();

    @Bean
    AiLanguageModelPort aiLanguageModelPort() {
        return (event, history, context) -> {
            throw new UnsupportedOperationException("not called by the metrics scrape tests");
        };
    }

    @Bean
    MeterRegistryCustomizer<MeterRegistry> registrationFailureRecorder() {
        return registry -> registry.config().onMeterRegistrationFailed(
                (id, reason) -> REGISTRATION_FAILURES.add(id + " -> " + reason));
    }

    /** A scrape: response content type and parsed body. */
    public record Scrape(int status, String contentType, PrometheusExposition exposition) {
    }

    /** GET {@code /actuator/prometheus} on the management port of the running context with an explicit Accept. */
    public static Scrape scrape(Environment environment, String accept) throws Exception {
        Integer port = environment.getProperty("local.management.port", Integer.class);
        if (port == null) {
            throw new IllegalStateException("no separate management server is running");
        }
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/prometheus"))
                        .header("Accept", accept).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        return new Scrape(response.statusCode(), response.headers().firstValue("Content-Type").orElse(""),
                PrometheusExposition.parse(response.body()));
    }
}
