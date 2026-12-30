package com.platform.analyzer.infrastructure.adapter.inbound.messaging;

import com.platform.analyzer.domain.model.enums.AiProvider;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerAiAnalysisMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.analyzer.domain.exception.AiAnalysisException;
import com.platform.analyzer.domain.model.enums.AnalysisOrigin;
import com.platform.analyzer.domain.model.enums.DiscardReason;
import com.platform.analyzer.domain.model.enums.HandoffEventKind;
import com.platform.analyzer.domain.model.enums.PodPhase;
import com.platform.analyzer.domain.model.enums.ProcessedOutcome;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.AiAnalysis;
import com.platform.analyzer.domain.model.valueobject.KubernetesEvent;
import com.platform.analyzer.domain.port.outbound.EventFlowMetricsPort;
import com.platform.analyzer.domain.port.outbound.LmMessagingPort;
import com.platform.analyzer.domain.port.outbound.MessagingHandoffMetricsPort;
import com.platform.analyzer.domain.service.PodAnalyzerService;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerEventFlowMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.metrics.MicrometerMessagingHandoffMetrics;
import com.platform.analyzer.infrastructure.adapter.outbound.resilience.ResilientAiLanguageModelAdapter;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.common.KafkaException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * pipeline-observability 20.2.2: event-flow and hand-off metrics of {@link PodEventConsumer}, with the real
 * Micrometer adapters of 20.2.1 on a {@code SimpleMeterRegistry}, a mocked {@link PodAnalyzerService}, a mocked
 * {@link LmMessagingPort} and a real {@link ObjectMapper}.
 */
class PodEventConsumerMetricsTest {

    private static final String RECEIVED = "pipeline.events.received";
    private static final String PROCESSED = "pipeline.events.processed";
    private static final String DISCARDED = "pipeline.events.discarded";
    private static final String HANDOFF = "pipeline.messaging.handoff.failures";

    private static final String POD = "payment-7d9f8b-xkp2q";

    private SimpleMeterRegistry registry;
    private PodAnalyzerService analyzer;
    private LmMessagingPort messaging;
    private PodEventConsumer consumer;

    private static KubernetesEvent event(PodPhase status) {
        return new KubernetesEvent(POD, "prod", status, Instant.parse("2026-01-01T00:00:00Z"));
    }

    private static AiAnalysis regular(String verdict) {
        return new AiAnalysis(POD, "prod", verdict, "OOMKilled", List.of("Increase memory"), List.of(), false,
                "llama3.1");
    }

    /** A fallback result built by the real decorator, the only producer of {@link AnalysisOrigin#FALLBACK}. */
    private static AiAnalysis fallback() {
        return new ResilientAiLanguageModelAdapter((e, h, c) -> regular("x"), CircuitBreaker.ofDefaults("t"), new MicrometerAiAnalysisMetrics(new SimpleMeterRegistry()), AiProvider.OLLAMA)
                .buildDegradedAnalysis(event(PodPhase.Failed));
    }

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        analyzer = mock(PodAnalyzerService.class);
        messaging = mock(LmMessagingPort.class);
        consumer = new PodEventConsumer(analyzer, messaging, new ObjectMapper(),
                new MicrometerEventFlowMetrics(registry), new MicrometerMessagingHandoffMetrics(registry));
    }

    private double count(String name, String key, String value) {
        Counter counter = registry.find(name).tag(key, value).counter();
        assertThat(counter).as(name + "{" + key + "=" + value + "}").isNotNull();
        return counter.count();
    }

    private double total(String name) {
        return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
    }

    private double received(PodPhase status) {
        return count(RECEIVED, "status", status.name());
    }

    private double processed(String outcome) {
        return count(PROCESSED, "outcome", outcome);
    }

    private double discarded(String reason) {
        return count(DISCARDED, "reason", reason);
    }

    private double handoff(String kind) {
        return count(HANDOFF, "event_kind", kind);
    }

    @Nested
    class ResolvedPath {

        @ParameterizedTest
        @EnumSource(value = PodPhase.class, names = {"Running", "Succeeded"})
        void healthyVerdictIsHandedOffAndCountedAsResolvedWithoutAnalysis(PodPhase status) {
            consumer.onPodEvent(event(status));

            assertThat(received(status)).isEqualTo(1);
            assertThat(total(RECEIVED)).isEqualTo(1);
            assertThat(processed("resolved")).isEqualTo(1);
            assertThat(total(PROCESSED)).isEqualTo(1);
            assertThat(total(DISCARDED)).isZero();
            assertThat(total(HANDOFF)).isZero();
            ArgumentCaptor<AiAnalysisEvent> published = ArgumentCaptor.forClass(AiAnalysisEvent.class);
            verify(messaging).publish(published.capture());
            assertThat(published.getValue().verdict()).isEqualTo("HEALTHY");
            verify(analyzer, never()).analyse(any());
        }

        @Test
        void synchronousPublishFailureCountsHandoffNotProcessedAndRethrowsTheSameInstance() {
            KafkaException failure = new KafkaException("sync send failure");
            doThrow(failure).when(messaging).publish(any());

            assertThatThrownBy(() -> consumer.onPodEvent(event(PodPhase.Running))).isSameAs(failure);

            assertThat(received(PodPhase.Running)).isEqualTo(1);
            assertThat(handoff("analysis_verdict")).isEqualTo(1);
            assertThat(handoff("lifecycle_change")).isZero();
            assertThat(total(PROCESSED)).isZero();
            assertThat(total(DISCARDED)).isZero();
        }
    }

    @Nested
    class AnalysisPath {

        @Test
        void regularResultIsCountedAsAnalyzed() {
            when(analyzer.analyse(any())).thenReturn(regular("CRITICAL_FAILURE"));

            consumer.onPodEvent(event(PodPhase.Failed));

            assertThat(received(PodPhase.Failed)).isEqualTo(1);
            assertThat(processed("analyzed")).isEqualTo(1);
            assertThat(total(PROCESSED)).isEqualTo(1);
            assertThat(total(DISCARDED)).isZero();
            assertThat(total(HANDOFF)).isZero();
            verify(messaging).publish(any());
        }

        @Test
        void fallbackResultIsCountedAsDegradedAndNeverAsAnalysisFailed() {
            AiAnalysis fallback = fallback();
            assertThat(fallback.origin()).isEqualTo(AnalysisOrigin.FALLBACK);
            when(analyzer.analyse(any())).thenReturn(fallback);

            consumer.onPodEvent(event(PodPhase.Failed));

            assertThat(processed("degraded")).isEqualTo(1);
            assertThat(processed("analyzed")).isZero();
            assertThat(discarded("analysis_failed")).isZero();
            verify(messaging).publish(any());
        }

        @Test
        void regularResultWhoseVerdictTextIsDegradedIsStillAnalyzed() {
            AiAnalysis lookalike = regular("DEGRADED");
            assertThat(lookalike.origin()).isEqualTo(AnalysisOrigin.REGULAR);
            when(analyzer.analyse(any())).thenReturn(lookalike);

            consumer.onPodEvent(event(PodPhase.Failed));

            assertThat(processed("analyzed")).isEqualTo(1);
            assertThat(processed("degraded")).isZero();
        }

        @ParameterizedTest
        @EnumSource(value = PodPhase.class, names = {"Pending", "Unknown"})
        void pendingAndUnknownFollowTheAnalysisPath(PodPhase status) {
            when(analyzer.analyse(any())).thenReturn(regular("TRANSIENT_ISSUE"));

            consumer.onPodEvent(event(status));

            assertThat(received(status)).isEqualTo(1);
            assertThat(processed("analyzed")).isEqualTo(1);
            verify(analyzer).analyse(any());
        }

        @Test
        void aiAnalysisExceptionFromAnalyseIsCountedAsAnalysisFailedAndSwallowedAsBefore() {
            when(analyzer.analyse(any())).thenThrow(new AiAnalysisException("provider failure"));

            assertThatCode(() -> consumer.onPodEvent(event(PodPhase.Failed))).doesNotThrowAnyException();

            assertThat(discarded("analysis_failed")).isEqualTo(1);
            assertThat(total(PROCESSED)).isZero();
            assertThat(total(HANDOFF)).isZero();
            verify(messaging, never()).publish(any());
        }

        @Test
        void otherRuntimeExceptionFromAnalyseCountsOnlyReceivedAndPropagates() {
            IllegalStateException failure = new IllegalStateException("repository down");
            when(analyzer.analyse(any())).thenThrow(failure);

            assertThatThrownBy(() -> consumer.onPodEvent(event(PodPhase.Failed))).isSameAs(failure);

            assertThat(received(PodPhase.Failed)).isEqualTo(1);
            assertThat(total(PROCESSED)).isZero();
            assertThat(total(DISCARDED)).isZero();
            assertThat(total(HANDOFF)).isZero();
        }
    }

    @Nested
    class PublishFailures {

        @Test
        void kafkaExceptionCountsHandoffNotProcessedNotAnalysisFailedAndRethrowsTheSameInstance() {
            when(analyzer.analyse(any())).thenReturn(regular("CRITICAL_FAILURE"));
            KafkaException failure = new KafkaException("max.block.ms expired");
            doThrow(failure).when(messaging).publish(any());

            assertThatThrownBy(() -> consumer.onPodEvent(event(PodPhase.Failed))).isSameAs(failure);

            assertThat(handoff("analysis_verdict")).isEqualTo(1);
            assertThat(total(PROCESSED)).isZero();
            assertThat(discarded("analysis_failed")).isZero();
            assertThat(total(DISCARDED)).isZero();
        }

        @Test
        void aSecondDeliveryAfterASynchronousPublishFailureIsAnalysedAgainWithoutCooldown() {
            when(analyzer.analyse(any())).thenReturn(regular("CRITICAL_FAILURE"));
            KafkaException failure = new KafkaException("sync send failure");
            doThrow(failure).doNothing().when(messaging).publish(any());

            assertThatThrownBy(() -> consumer.onPodEvent(event(PodPhase.Failed))).isSameAs(failure);
            consumer.onPodEvent(event(PodPhase.Failed));

            verify(analyzer, times(2)).analyse(any());
            assertThat(received(PodPhase.Failed)).isEqualTo(2);
            assertThat(handoff("analysis_verdict")).isEqualTo(1);
            assertThat(processed("analyzed")).isEqualTo(1);
            assertThat(discarded("cooldown")).isZero();
        }

        @Test
        void aiAnalysisExceptionFromPublishIsNotAHandoffFailureAndKeepsTheExistingOuterCatch() {
            when(analyzer.analyse(any())).thenReturn(regular("CRITICAL_FAILURE"));
            doThrow(new AiAnalysisException("not a messaging failure")).when(messaging).publish(any());

            assertThatCode(() -> consumer.onPodEvent(event(PodPhase.Failed))).doesNotThrowAnyException();

            assertThat(total(HANDOFF)).isZero();
            assertThat(total(PROCESSED)).isZero();
            assertThat(discarded("analysis_failed")).isEqualTo(1);
        }
    }

    @Nested
    class DeliveriesAndCooldown {

        @Test
        void twoFailedEventsOfTheSameDeploymentAreTwoDeliveriesOneAnalysisAndOneCooldownDiscard() {
            when(analyzer.analyse(any())).thenReturn(regular("CRITICAL_FAILURE"));

            consumer.onPodEvent(event(PodPhase.Failed));
            consumer.onPodEvent(event(PodPhase.Failed));

            assertThat(received(PodPhase.Failed)).isEqualTo(2);
            verify(analyzer, times(1)).analyse(any());
            assertThat(processed("analyzed")).isEqualTo(1);
            assertThat(discarded("cooldown")).isEqualTo(1);
            assertThat(total(DISCARDED)).isEqualTo(1);
        }

        @Test
        void nullStatusIsReceivedAsUnknownAndFailsWithTheSameNullPointerExceptionAsBefore() {
            assertThatThrownBy(() -> consumer.onPodEvent(event(null)))
                    .isInstanceOf(NullPointerException.class)
                    .satisfies(e -> assertThat(Arrays.stream(e.getStackTrace())
                            .filter(f -> f.getClassName().equals(PodEventConsumer.class.getName()))
                            .findFirst().orElseThrow().getMethodName()).isEqualTo("requiresAnalysis"));

            assertThat(received(PodPhase.Unknown)).isEqualTo(1);
            assertThat(total(RECEIVED)).isEqualTo(1);
            assertThat(total(PROCESSED)).isZero();
            assertThat(total(DISCARDED)).isZero();
            assertThat(total(HANDOFF)).isZero();
            verify(analyzer, never()).analyse(any());
            verify(messaging, never()).publish(any());
        }
    }

    @Nested
    class OrderAndNotActionable {

        @Test
        void receivedThenPublishThenProcessedOnTheAnalysisPath() {
            EventFlowMetricsPort flow = mock(EventFlowMetricsPort.class);
            PodEventConsumer withDouble = new PodEventConsumer(analyzer, messaging, new ObjectMapper(), flow,
                    mock(MessagingHandoffMetricsPort.class));
            when(analyzer.analyse(any())).thenReturn(regular("CRITICAL_FAILURE"));

            withDouble.onPodEvent(event(PodPhase.Failed));

            InOrder order = inOrder(flow, analyzer, messaging);
            order.verify(flow).received(PodPhase.Failed);
            order.verify(analyzer).analyse(any());
            order.verify(messaging).publish(any());
            order.verify(flow).processed(ProcessedOutcome.ANALYZED);
        }

        @Test
        void receivedThenPublishThenProcessedOnTheResolvedPath() {
            EventFlowMetricsPort flow = mock(EventFlowMetricsPort.class);
            MessagingHandoffMetricsPort handoff = mock(MessagingHandoffMetricsPort.class);
            PodEventConsumer withDouble = new PodEventConsumer(analyzer, messaging, new ObjectMapper(), flow, handoff);

            withDouble.onPodEvent(event(PodPhase.Running));

            InOrder order = inOrder(flow, messaging);
            order.verify(flow).received(PodPhase.Running);
            order.verify(messaging).publish(any());
            order.verify(flow).processed(ProcessedOutcome.RESOLVED);
            verify(handoff, never()).failure(any(HandoffEventKind.class));
        }

        @ParameterizedTest
        @EnumSource(PodPhase.class)
        void notActionableIsNotReachedByAnyPodPhase(PodPhase status) {
            when(analyzer.analyse(any())).thenReturn(regular("CRITICAL_FAILURE"));

            consumer.onPodEvent(event(status));

            assertThat(discarded("not_actionable")).isZero();
        }

        @Test
        void theDefensiveNotActionableInstrumentationExistsInOnPodEvent() {
            JavaClass consumerClass = new ClassFileImporter().importClass(PodEventConsumer.class);

            assertThat(consumerClass.getFieldAccessesFromSelf())
                    .filteredOn(a -> a.getTarget().getOwner().isEquivalentTo(DiscardReason.class))
                    .filteredOn(a -> a.getTarget().getName().equals("NOT_ACTIONABLE"))
                    .extracting(a -> a.getOrigin().getName())
                    .containsExactly("onPodEvent");
        }
    }
}
