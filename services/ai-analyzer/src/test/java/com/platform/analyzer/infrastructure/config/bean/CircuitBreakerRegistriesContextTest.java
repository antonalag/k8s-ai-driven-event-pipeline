package com.platform.analyzer.infrastructure.config.bean;

import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.domain.port.outbound.AiLanguageModelPort;
import com.platform.analyzer.infrastructure.adapter.outbound.resilience.CircuitBreakerStateAdapter;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.6 (R4): the real resilience configurations together with
 * {@link CircuitBreakerMetricsConfig}, without Kafka or OpenSearch: three registries, each with its circuit breaker,
 * {@link CircuitBreakerStateAdapter} bound to the MCP registry, three binders, no ambiguous injection.
 */
class CircuitBreakerRegistriesContextTest {

    @Test
    void threeRegistriesThreeBreakersThreeBindersAndTheStateAdapterUsesTheMcpRegistry() {
        CircuitBreakerContextFixture.runner().run(context -> {
            // no NoUniqueBeanDefinitionException (nor any other startup failure)
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(KafkaTemplate.class).doesNotHaveBean(ElasticsearchOperations.class);

            Map<String, CircuitBreakerRegistry> registries = context.getBeansOfType(CircuitBreakerRegistry.class);
            assertThat(registries).containsOnlyKeys(
                    "aiCircuitBreakerRegistry", "mcpCircuitBreakerRegistry", "mutationCircuitBreakerRegistry");
            assertThat(names(registries.get("aiCircuitBreakerRegistry"))).containsExactly("aiLanguageModel");
            assertThat(names(registries.get("mcpCircuitBreakerRegistry"))).containsExactly("mcpCircuitBreaker");
            assertThat(names(registries.get("mutationCircuitBreakerRegistry")))
                    .containsExactly("mutationCircuitBreaker");

            Map<String, CircuitBreaker> breakers = context.getBeansOfType(CircuitBreaker.class);
            assertThat(breakers).containsOnlyKeys("aiCircuitBreaker", "mcpCircuitBreaker", "mutationCircuitBreaker");
            assertThat(registries.get("mcpCircuitBreakerRegistry").circuitBreaker("mcpCircuitBreaker"))
                    .isSameAs(breakers.get("mcpCircuitBreaker"));
            assertThat(registries.get("mutationCircuitBreakerRegistry").circuitBreaker("mutationCircuitBreaker"))
                    .isSameAs(breakers.get("mutationCircuitBreaker"));

            Map<String, MeterBinder> binders = context.getBeansOfType(MeterBinder.class);
            assertThat(binders).containsOnlyKeys(
                    "aiCircuitBreakerMetrics", "mcpCircuitBreakerMetrics", "mutationCircuitBreakerMetrics");
            assertThat(binders.values()).allSatisfy(b -> assertThat(b).isInstanceOf(TaggedCircuitBreakerMetrics.class));

            CircuitBreakerStateAdapter adapter = context.getBean(CircuitBreakerStateAdapter.class);
            assertThat(ReflectionTestUtils.getField(adapter, "circuitBreakerRegistry"))
                    .isSameAs(registries.get("mcpCircuitBreakerRegistry"));
            assertThat(adapter.getMcpCircuitBreakerState()).isEqualTo("CLOSED");
            breakers.get("aiCircuitBreaker").transitionToOpenState();
            breakers.get("mutationCircuitBreaker").transitionToOpenState();
            assertThat(adapter.getMcpCircuitBreakerState()).as("other registries do not leak").isEqualTo("CLOSED");
            breakers.get("mcpCircuitBreaker").transitionToOpenState();
            assertThat(adapter.getMcpCircuitBreakerState()).isEqualTo("OPEN");
        });
    }

    @Test
    void theAiDecoratorStillUsesTheAiCircuitBreakerBean() {
        CircuitBreakerContextFixture.runner().run(context -> {
            AiLanguageModelPort decorated = context.getBean(AiLanguageModelPort.class);
            KubernetesEvent event = new KubernetesEvent("api-7d9f8b-xkp2q", "prod", PodPhase.Failed, Instant.now());

            assertThat(decorated.analyze(event, List.of())).isSameAs(CircuitBreakerContextFixture.DELEGATE_RESULT);
            assertThat(context.getBean("aiCircuitBreaker", CircuitBreaker.class).getMetrics()
                    .getNumberOfSuccessfulCalls()).isEqualTo(1);
        });
    }

    private static List<String> names(CircuitBreakerRegistry registry) {
        return registry.getAllCircuitBreakers().stream().map(CircuitBreaker::getName).toList();
    }
}
