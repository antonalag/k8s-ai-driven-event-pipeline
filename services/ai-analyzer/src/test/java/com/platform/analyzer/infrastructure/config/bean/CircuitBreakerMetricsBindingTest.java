package com.platform.analyzer.infrastructure.config.bean;

import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.domain.port.outbound.AiLanguageModelPort;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.6 (R2): each registry is bound exactly once. The original criterion (one successful AI
 * call yields one {@code calls{name=aiLanguageModel,kind=successful}} timer with {@code count()} 1 and 48 meters) is
 * kept, and reinforced by observing meter additions and removals from before the binders run. Two negative controls
 * show what each check detects: a re-binding of the same binder (remove-then-register of the same ids) passes the
 * original criterion and fails the reinforced one; a second binder instance is caught by the original criterion.
 */
class CircuitBreakerMetricsBindingTest {

    private static final KubernetesEvent EVENT =
            new KubernetesEvent("api-7d9f8b-xkp2q", "prod", PodPhase.Failed, Instant.parse("2026-01-01T00:00:00Z"));

    @Configuration
    static class RecorderConfig {
        @Bean
        MeterLifecycleRecorder meterLifecycleRecorder() {
            return new MeterLifecycleRecorder();
        }

        /** Applied by Spring Boot to the registry before any MeterBinder is bound. */
        @Bean
        MeterRegistryCustomizer<MeterRegistry> recordMeterLifecycle(MeterLifecycleRecorder recorder) {
            return recorder::attachTo;
        }
    }

    private static Collection<Timer> successfulAiCalls(MeterRegistry registry) {
        return registry.find("resilience4j.circuitbreaker.calls")
                .tag("name", "aiLanguageModel").tag("kind", "successful").timers();
    }

    private static long circuitBreakerMeters(MeterRegistry registry) {
        return registry.getMeters().stream()
                .filter(m -> m.getId().getName().startsWith(MeterLifecycleRecorder.PREFIX)).count();
    }

    @Test
    void theRealContextBindsEachRegistryExactlyOnce() {
        CircuitBreakerContextFixture.runner().withUserConfiguration(RecorderConfig.class).run(context -> {
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            MeterLifecycleRecorder recorder = context.getBean(MeterLifecycleRecorder.class);

            // reinforced: lifecycle observed from before the binding
            recorder.assertBoundExactlyOnce(48);
            assertThat(recorder.added()).containsExactlyInAnyOrderElementsOf(
                    registry.getMeters().stream().map(m -> m.getId())
                            .filter(id -> id.getName().startsWith(MeterLifecycleRecorder.PREFIX)).toList());

            // original criterion
            context.getBean(AiLanguageModelPort.class).analyze(EVENT, List.of());
            Collection<Timer> timers = successfulAiCalls(registry);
            assertThat(timers).hasSize(1);
            assertThat(timers.iterator().next().count()).isEqualTo(1);
            assertThat(circuitBreakerMeters(registry)).isEqualTo(48);

            // still no re-registration after the call
            recorder.assertBoundExactlyOnce(48);
        });
    }

    private static CircuitBreakerRegistry singleBreakerRegistry() {
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.ofDefaults();
        registry.circuitBreaker("aiLanguageModel");
        return registry;
    }

    @Test
    void negativeControlReBindingTheSameBinderPassesTheOriginalCriterionButFailsTheReinforcedOne() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        MeterLifecycleRecorder recorder = new MeterLifecycleRecorder();
        recorder.attachTo(meterRegistry);
        CircuitBreakerRegistry breakers = singleBreakerRegistry();
        TaggedCircuitBreakerMetrics binder = TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers);

        binder.bindTo(meterRegistry);
        binder.bindTo(meterRegistry); // duplicated binding: removeMetrics() then register the same ids again
        CircuitBreaker breaker = breakers.circuitBreaker("aiLanguageModel");
        breaker.executeSupplier(() -> "ok");

        // the original criterion alone would pass ...
        assertThat(successfulAiCalls(meterRegistry)).hasSize(1);
        assertThat(successfulAiCalls(meterRegistry).iterator().next().count()).isEqualTo(1);
        assertThat(circuitBreakerMeters(meterRegistry)).isEqualTo(16);
        // ... the reinforced observation detects the duplicated binding
        assertThat(recorder.duplicatedAdditions()).hasSize(16);
        assertThat(recorder.removed()).hasSize(16);
    }

    @Test
    void negativeControlASecondBinderInstanceIsDetectedByTheOriginalCriterion() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        MeterLifecycleRecorder recorder = new MeterLifecycleRecorder();
        recorder.attachTo(meterRegistry);
        CircuitBreakerRegistry breakers = singleBreakerRegistry();

        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meterRegistry);
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meterRegistry);
        breakers.circuitBreaker("aiLanguageModel").executeSupplier(() -> "ok");

        // the meter exists once but two listeners record into it
        assertThat(successfulAiCalls(meterRegistry)).hasSize(1);
        assertThat(successfulAiCalls(meterRegistry).iterator().next().count()).isEqualTo(2);
    }
}
