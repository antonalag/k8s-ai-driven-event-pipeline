package com.platform.analyzer.config;

import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.domain.port.outbound.AiLanguageModelPort;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerAiAnalysisMetrics;
import com.platform.analyzer.infrastructure.config.bean.AiProviderValidator;
import com.platform.analyzer.infrastructure.config.bean.ResilienceConfig;
import com.platform.analyzer.infrastructure.config.properties.PlatformProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.3: the real {@code resilientAiLanguageModelPort} bean of {@link ResilienceConfig} maps
 * the validated {@code platform.ai.provider} exactly to the {@code provider} label; any other value records nothing.
 * The context does not contain {@link AiProviderValidator}.
 */
class ResilienceConfigProviderMappingTest {

    private static final String NAME = "pipeline.ai.analysis.duration";
    private static final KubernetesEvent EVENT =
            new KubernetesEvent("api-7d9f8b-xkp2q", "prod", PodPhase.Failed, Instant.parse("2026-01-01T00:00:00Z"));
    private static final AiAnalysis DELEGATE_RESULT =
            new AiAnalysis("api-7d9f8b-xkp2q", "prod", "CRITICAL_FAILURE", "OOMKilled", List.of("Increase memory"));

    @Configuration
    @EnableConfigurationProperties(PlatformProperties.class)
    static class Delegate {
        @Bean
        AiLanguageModelPort aiLanguageModelPort() {
            return (event, history, context) -> DELEGATE_RESULT;
        }

        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        MicrometerAiAnalysisMetrics aiAnalysisMetrics(MeterRegistry meterRegistry) {
            return new MicrometerAiAnalysisMetrics(meterRegistry);
        }
    }

    private static ApplicationContextRunner runner(String provider) {
        return new ApplicationContextRunner()
                .withUserConfiguration(Delegate.class, ResilienceConfig.class, ValidationAutoConfiguration.class)
                .withPropertyValues(
                        "platform.ai.provider=" + provider,
                        "platform.resilience.circuit-breaker.sliding-window-size=10",
                        "platform.resilience.circuit-breaker.failure-rate-threshold=50",
                        "platform.resilience.circuit-breaker.wait-duration-in-open-state=30",
                        "platform.resilience.circuit-breaker.permitted-calls-in-half-open=3");
    }

    private static long count(MeterRegistry registry, String provider, String outcome) {
        Timer timer = registry.find(NAME).tag("provider", provider).tag("outcome", outcome).timer();
        assertThat(timer).isNotNull();
        return timer.count();
    }

    private static long total(MeterRegistry registry) {
        return registry.find(NAME).timers().stream().mapToLong(Timer::count).sum();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ollama", "byok"})
    void theRealBeanLabelsTheAttemptWithTheConfiguredProvider(String provider) {
        runner(provider).run(context -> {
            assertThat(context).doesNotHaveBean(AiProviderValidator.class);
            MeterRegistry registry = context.getBean(MeterRegistry.class);

            AiAnalysis result = context.getBean(AiLanguageModelPort.class).analyze(EVENT, List.of());

            assertThat(result).isSameAs(DELEGATE_RESULT);
            assertThat(count(registry, provider, "success")).isEqualTo(1);
            assertThat(total(registry)).isEqualTo(1);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"OLLAMA", "Byok", "openai", "ollama-local"})
    void anUnknownProviderValueRecordsNothingAndKeepsTheDecoratorBehavior(String provider) {
        runner(provider).run(context -> {
            assertThat(context).doesNotHaveBean(AiProviderValidator.class);
            MeterRegistry registry = context.getBean(MeterRegistry.class);

            AiAnalysis result = context.getBean(AiLanguageModelPort.class).analyze(EVENT, List.of());

            assertThat(result).isSameAs(DELEGATE_RESULT);
            assertThat(registry.find(NAME).timers()).hasSize(6);
            assertThat(total(registry)).isZero();
        });
    }

    @Test
    void theRawPropertyValueIsNeverALabelValue() {
        runner("openai").run(context -> {
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            context.getBean(AiLanguageModelPort.class).analyze(EVENT, List.of());

            assertThat(registry.find(NAME).timers()).extracting(t -> t.getId().getTag("provider"))
                    .containsOnly("ollama", "byok");
        });
    }
}
