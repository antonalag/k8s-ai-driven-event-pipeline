package com.platform.analyzer.infrastructure.config.bean;

import com.platform.analyzer.domain.exception.AiAnalysisException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.6 (R5): the AI circuit breaker built from the new {@code aiCircuitBreakerRegistry} bean
 * has the same configuration as the one built by the code before the split (replicated below with the same property
 * values), compared through getters and through behavior where no getter exists.
 */
class AiCircuitBreakerConfigEquivalenceTest {

    /** Replica of the configuration built by {@code ResilienceConfig.aiCircuitBreaker} before 20.2.6. */
    private static CircuitBreakerConfig configBeforeTheSplit() {
        return CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(20)
                .failureRateThreshold(60)
                .waitDurationInOpenState(Duration.ofSeconds(10))
                .permittedNumberOfCallsInHalfOpenState(5)
                .recordExceptions(AiAnalysisException.class, ResourceAccessException.class)
                .build();
    }

    private static final List<Throwable> PROBES = List.of(
            new AiAnalysisException("provider failure"),
            new ResourceAccessException("network failure"),
            new RuntimeException("not recorded"),
            new IllegalStateException("not recorded"));

    @Test
    void theNewBeanKeepsExactlyTheConfigurationOfTheCodeBeforeTheSplit() {
        CircuitBreakerContextFixture.runner().run(context -> {
            CircuitBreaker breaker = context.getBean("aiCircuitBreaker", CircuitBreaker.class);
            CircuitBreakerConfig actual = breaker.getCircuitBreakerConfig();
            CircuitBreakerConfig expected = configBeforeTheSplit();

            assertThat(breaker.getName()).isEqualTo("aiLanguageModel");
            assertThat(actual.getSlidingWindowType())
                    .isEqualTo(expected.getSlidingWindowType())
                    .isEqualTo(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED);
            assertThat(actual.getSlidingWindowSize()).isEqualTo(expected.getSlidingWindowSize()).isEqualTo(20);
            assertThat(actual.getFailureRateThreshold()).isEqualTo(expected.getFailureRateThreshold()).isEqualTo(60f);
            assertThat(actual.getPermittedNumberOfCallsInHalfOpenState())
                    .isEqualTo(expected.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(5);
            assertThat(actual.getMinimumNumberOfCalls()).isEqualTo(expected.getMinimumNumberOfCalls());
            assertThat(actual.getSlowCallRateThreshold()).isEqualTo(expected.getSlowCallRateThreshold());
            assertThat(actual.getSlowCallDurationThreshold()).isEqualTo(expected.getSlowCallDurationThreshold());
            assertThat(actual.getMaxWaitDurationInHalfOpenState())
                    .isEqualTo(expected.getMaxWaitDurationInHalfOpenState());
            assertThat(actual.isAutomaticTransitionFromOpenToHalfOpenEnabled())
                    .isEqualTo(expected.isAutomaticTransitionFromOpenToHalfOpenEnabled());

            // wait in open state: no direct getter, compared through the interval function
            for (int attempt = 1; attempt <= 5; attempt++) {
                assertThat(actual.getWaitIntervalFunctionInOpenState().apply(attempt))
                        .as("wait interval for attempt %d", attempt)
                        .isEqualTo(expected.getWaitIntervalFunctionInOpenState().apply(attempt));
            }
            assertThat(actual.getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(10_000L);

            // recorded exceptions: no direct getter, compared through the predicates
            for (Throwable probe : PROBES) {
                assertThat(actual.getRecordExceptionPredicate().test(probe)).as("record " + probe)
                        .isEqualTo(expected.getRecordExceptionPredicate().test(probe));
                assertThat(actual.getIgnoreExceptionPredicate().test(probe)).as("ignore " + probe)
                        .isEqualTo(expected.getIgnoreExceptionPredicate().test(probe));
            }
            assertThat(actual.getRecordExceptionPredicate().test(new AiAnalysisException("x"))).isTrue();
            assertThat(actual.getRecordExceptionPredicate().test(new ResourceAccessException("x"))).isTrue();
            assertThat(actual.getRecordExceptionPredicate().test(new RuntimeException("x"))).isFalse();
        });
    }

    @Test
    void theCircuitBreakerBeanIsTheOneHeldByTheAiRegistry() {
        CircuitBreakerContextFixture.runner().run(context -> {
            CircuitBreakerRegistry registry = context.getBean("aiCircuitBreakerRegistry", CircuitBreakerRegistry.class);
            CircuitBreaker breaker = context.getBean("aiCircuitBreaker", CircuitBreaker.class);

            assertThat(registry.getAllCircuitBreakers()).containsExactly(breaker);
            assertThat(registry.circuitBreaker("aiLanguageModel")).isSameAs(breaker);
            assertThat(registry.getDefaultConfig()).isSameAs(breaker.getCircuitBreakerConfig());
        });
    }
}
