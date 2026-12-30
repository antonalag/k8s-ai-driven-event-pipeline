package com.platform.analyzer.infrastructure.config.bean;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Binds the three Resilience4j circuit-breaker registries to Micrometer (pipeline-observability 20.2.6, D10/D17):
 * one {@link TaggedCircuitBreakerMetrics} per registry, each injected with an explicit {@link Qualifier}. Spring Boot
 * binds {@link MeterBinder} beans to the meter registry exactly once; no Resilience4j Spring Boot starter is used.
 * Meters: {@code resilience4j.circuitbreaker.*} with tags {@code name}, {@code state} and {@code kind} only.
 */
@Configuration
public class CircuitBreakerMetricsConfig {

    @Bean
    MeterBinder aiCircuitBreakerMetrics(@Qualifier("aiCircuitBreakerRegistry") CircuitBreakerRegistry registry) {
        return TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry);
    }

    @Bean
    MeterBinder mcpCircuitBreakerMetrics(@Qualifier("mcpCircuitBreakerRegistry") CircuitBreakerRegistry registry) {
        return TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry);
    }

    @Bean
    MeterBinder mutationCircuitBreakerMetrics(
            @Qualifier("mutationCircuitBreakerRegistry") CircuitBreakerRegistry registry) {
        return TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry);
    }
}
