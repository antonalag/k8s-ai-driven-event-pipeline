package com.platform.analyzer.infrastructure.config.bean;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * pipeline-observability 20.2.6 (R5): the state-transition listener of the AI circuit breaker is preserved after the
 * registry split; each controlled transition produces exactly one log event with the existing level and message.
 */
class AiCircuitBreakerTransitionLoggingTest {

    private Logger logger;
    private ListAppender<ILoggingEvent> appender;
    private Level previousLevel;

    @BeforeEach
    void attach() {
        logger = (Logger) LoggerFactory.getLogger(ResilienceConfig.class);
        previousLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
        logger.setLevel(previousLevel);
    }

    @Test
    void everyTransitionOfTheAiCircuitBreakerIsLoggedOnceWithTheExistingLevelAndMessage() {
        CircuitBreakerContextFixture.runner().run(context -> {
            CircuitBreaker breaker = context.getBean("aiCircuitBreaker", CircuitBreaker.class);
            appender.list.clear();

            breaker.transitionToOpenState();       // CLOSED -> OPEN
            breaker.transitionToHalfOpenState();   // OPEN -> HALF_OPEN
            breaker.transitionToClosedState();     // HALF_OPEN -> CLOSED
            breaker.transitionToOpenState();       // CLOSED -> OPEN
            breaker.transitionToHalfOpenState();   // OPEN -> HALF_OPEN
            breaker.transitionToOpenState();       // HALF_OPEN -> OPEN

            assertThat(appender.list).hasSize(6);
            assertThat(appender.list).extracting(ILoggingEvent::getLevel).containsExactly(
                    Level.ERROR, Level.INFO, Level.INFO, Level.ERROR, Level.INFO, Level.WARN);
            assertThat(appender.list.get(0).getFormattedMessage())
                    .startsWith("Circuit breaker state transition. fromState=CLOSED, toState=OPEN, failureRate=")
                    .endsWith("%");
            assertThat(appender.list.get(1).getFormattedMessage())
                    .isEqualTo("Circuit breaker state transition. fromState=OPEN, toState=HALF_OPEN");
            assertThat(appender.list.get(2).getFormattedMessage())
                    .isEqualTo("Circuit breaker state transition. fromState=HALF_OPEN, toState=CLOSED, recovered=true");
            assertThat(appender.list.get(5).getFormattedMessage())
                    .isEqualTo("Circuit breaker state transition. fromState=HALF_OPEN, toState=OPEN, recoveryFailed=true");
        });
    }
}
