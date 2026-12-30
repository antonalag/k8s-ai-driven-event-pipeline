package com.platform.analyzer.infrastructure.config.bean;

import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.port.outbound.AiLanguageModelPort;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerAiAnalysisMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.resilience.CircuitBreakerStateAdapter;
import com.platform.analyzer.infrastructure.config.properties.McpProperties;
import com.platform.analyzer.infrastructure.config.properties.PlatformProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * pipeline-observability 20.2.6: an {@link ApplicationContextRunner} with the three real resilience configurations,
 * {@link CircuitBreakerMetricsConfig}, the real {@link CircuitBreakerStateAdapter} and the minimal Micrometer
 * auto-configuration (a {@code SimpleMeterRegistry}). No Kafka, no OpenSearch; the AI delegate is a lambda.
 */
final class CircuitBreakerContextFixture {

    static final AiAnalysis DELEGATE_RESULT =
            new AiAnalysis("api-7d9f8b-xkp2q", "prod", "CRITICAL_FAILURE", "OOMKilled", List.of("x"));

    private CircuitBreakerContextFixture() {
    }

    @Configuration
    @EnableConfigurationProperties({PlatformProperties.class, McpProperties.class})
    static class TestBeans {
        @Bean
        AiLanguageModelPort aiLanguageModelPort() {
            return (event, history, context) -> DELEGATE_RESULT;
        }

        @Bean
        MicrometerAiAnalysisMetrics aiAnalysisMetrics(MeterRegistry meterRegistry) {
            return new MicrometerAiAnalysisMetrics(meterRegistry);
        }
    }

    static ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        MetricsAutoConfiguration.class,
                        CompositeMeterRegistryAutoConfiguration.class,
                        SimpleMetricsExportAutoConfiguration.class,
                        ValidationAutoConfiguration.class))
                .withUserConfiguration(TestBeans.class, ResilienceConfig.class, McpResilienceConfig.class,
                        MutationResilienceConfig.class, CircuitBreakerMetricsConfig.class,
                        CircuitBreakerStateAdapter.class)
                .withPropertyValues(
                        "platform.ai.provider=ollama",
                        // same values as the defaults of application.properties
                        "platform.resilience.circuit-breaker.sliding-window-size=20",
                        "platform.resilience.circuit-breaker.failure-rate-threshold=60",
                        "platform.resilience.circuit-breaker.wait-duration-in-open-state=10",
                        "platform.resilience.circuit-breaker.permitted-calls-in-half-open=5",
                        "platform.mcp.server-url=http://localhost:3001",
                        "platform.mcp.connection-timeout=5",
                        "platform.mcp.read-timeout=10",
                        "platform.mcp.max-prompt-bytes=65536",
                        "platform.mcp.circuit-breaker.sliding-window-size=10",
                        "platform.mcp.circuit-breaker.failure-rate-threshold=50",
                        "platform.mcp.circuit-breaker.wait-duration-in-open-state=30",
                        "platform.mcp.circuit-breaker.permitted-calls-in-half-open=3",
                        "platform.resilience.mutation.sliding-window-size=5",
                        "platform.resilience.mutation.failure-rate-threshold=50",
                        "platform.resilience.mutation.wait-duration-in-open-state=30",
                        "platform.resilience.mutation.permitted-calls-in-half-open=2");
    }
}
