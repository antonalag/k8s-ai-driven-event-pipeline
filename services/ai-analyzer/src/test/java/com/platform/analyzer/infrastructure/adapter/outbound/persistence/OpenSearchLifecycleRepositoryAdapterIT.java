package com.platform.analyzer.infrastructure.adapter.outbound.persistence;

import com.platform.analyzer.domain.exception.AnalysisAlreadyResolvedException;
import com.platform.analyzer.domain.exception.AnalysisNotFoundException;
import com.platform.analyzer.domain.exception.InvalidLifecycleEventException;
import com.platform.analyzer.domain.exception.TransientPersistenceException;
import com.platform.analyzer.domain.model.entity.AnalysisLifecycle;
import com.platform.analyzer.domain.model.enums.AnalysisStatus;
import com.platform.analyzer.domain.model.enums.LifecycleUpdateOutcome;
import com.platform.analyzer.domain.model.event.AiAnalysisEvent;
import com.platform.analyzer.domain.model.valueobject.LifecycleUpdateResult;
import com.platform.analyzer.domain.model.valueobject.PersistableAnalysis;
import com.platform.analyzer.infrastructure.config.bean.OpenSearchRepositoryConfig;
import com.platform.analyzer.infrastructure.integration.LogCapture;
import com.platform.analyzer.infrastructure.integration.OpenSearchClientTestSupport;
import com.platform.analyzer.infrastructure.integration.OpenSearchTestContainer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * The lifecycle adapter against a REAL OpenSearch on the service's own Spring Data repository.
 * The version conflicts are real: a competing writer changes the document between the adapter's read and its
 * write (a hook on the repository's {@code findById}), and OpenSearch itself rejects the stale write with HTTP 409
 * ({@code OptimisticLockingFailureException}). Nothing here simulates the server's answer.
 */
@Tag("integration")
@Testcontainers
@DisplayName("OpenSearchLifecycleRepositoryAdapter against a real OpenSearch")
class OpenSearchLifecycleRepositoryAdapterIT {

    @Container
    static final GenericContainer<?> OPENSEARCH = OpenSearchTestContainer.create();

    private static final Instant ANALYZED_AT = Instant.parse("2026-07-30T10:15:30.123456789Z");
    private static final String POD = "chaos-crashloop-pod";
    private static final String ID = POD + "-1785406530123";
    private static final Instant T1 = Instant.parse("2026-07-30T10:20:00.250Z");
    private static final Instant T2 = Instant.parse("2026-07-30T10:21:00.500Z");

    // ── fixture ───────────────────────────────────────────────────────────────

    /** The real repository plus counters and a hook between the adapter's read and write. */
    private static final class SpyRepository {
        final SpringDataAiAnalysisRepository real;
        final SpringDataAiAnalysisRepository proxy;
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        final List<Throwable> writeFailures = new CopyOnWriteArrayList<>();
        final AtomicReference<Runnable> afterNextRead = new AtomicReference<>();
        volatile Runnable afterEveryRead;

        SpyRepository(SpringDataAiAnalysisRepository real) {
            this.real = real;
            this.proxy = mock(SpringDataAiAnalysisRepository.class, AdditionalAnswers.delegatesTo(real));
            doAnswer(invocation -> {
                reads.incrementAndGet();
                Object result = real.findById(invocation.getArgument(0));   // the adapter's read happens first
                Runnable once = afterNextRead.getAndSet(null);
                if (once != null) {
                    once.run();                                                // then a competitor changes the document
                }
                Runnable every = afterEveryRead;
                if (every != null) {
                    every.run();
                }
                return result;
            }).when(proxy).findById(anyString());
            doAnswer(invocation -> {
                writes.incrementAndGet();
                try {
                    return real.save(invocation.getArgument(0));
                } catch (RuntimeException e) {
                    writeFailures.add(e);
                    throw e;
                }
            }).when(proxy).save(any());
        }

        OpenSearchLifecycleRepositoryAdapter adapter() {
            return new OpenSearchLifecycleRepositoryAdapter(proxy);
        }
    }

    private record Fixture(ElasticsearchOperations operations, SpringDataAiAnalysisRepository real,
                           OpenSearchAnalysisRepository creator, OpenSearchLifecycleRepositoryAdapter direct) {

        PersistableAnalysis analysis(String pod, Instant analyzedAt) {
            return PersistableAnalysis.fromEvent(new AiAnalysisEvent(pod, "chaos-validation", "CRITICAL_FAILURE",
                    "root cause", List.of("kubectl get pods"), List.of("describe_pod"), true, "llama3.1",
                    analyzedAt, Instant.parse("2026-07-30T10:15:29.500Z")));
        }

        String create() {
            return creator.saveIfAbsent(analysis(POD, ANALYZED_AT)) == null ? null : ID;
        }

        AiAnalysisDocument stored(String id) {
            return real.findById(id).orElseThrow();
        }

        long count() {
            return real.count();
        }
    }

    private static void withFixture(Consumer<Fixture> test) {
        OpenSearchClientTestSupport.runner(OpenSearchTestContainer.uri(OPENSEARCH), null, null, false)
                .withPropertyValues("platform.storage.type=opensearch")
                .withUserConfiguration(OpenSearchRepositoryConfig.class, OpenSearchAnalysisRepository.class,
                        OpenSearchLifecycleRepositoryAdapter.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ElasticsearchOperations operations = context.getBean(ElasticsearchOperations.class);
                    IndexOperations indexOps = operations.indexOps(AiAnalysisDocument.class);
                    if (indexOps.exists()) {
                        indexOps.delete();
                    }
                    indexOps.createWithMapping();
                    test.accept(new Fixture(operations, context.getBean(SpringDataAiAnalysisRepository.class),
                            context.getBean(OpenSearchAnalysisRepository.class),
                            context.getBean(OpenSearchLifecycleRepositoryAdapter.class)));
                });
    }

    private static void touchLabels(SpringDataAiAnalysisRepository real, String id, String key) {
        AiAnalysisDocument doc = real.findById(id).orElseThrow();
        Map<String, String> labels = doc.getLabels() == null ? new HashMap<>() : new HashMap<>(doc.getLabels());
        labels.put(key, "competitor");
        doc.setLabels(labels);
        real.save(doc);
    }

    // ── basic behavior ────────────────────────────────────────────────────────

    @Test
    @DisplayName("updates an existing PENDING document: status, resolvedAt and reason are persisted, the rest is untouched")
    void appliesToAnExistingDocument() {
        withFixture(f -> {
            f.create();
            long versionBefore = f.stored(ID).getSeqNoPrimaryTerm().sequenceNumber();

            LifecycleUpdateResult result = f.direct().updateStatus(ID, AnalysisStatus.DISMISSED, T1, "operator dismissed");

            assertThat(result).isEqualTo(new LifecycleUpdateResult(LifecycleUpdateOutcome.APPLIED, AnalysisStatus.DISMISSED));
            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getStatus()).isEqualTo("DISMISSED");
            assertThat(doc.getResolvedAt()).isEqualTo(T1);
            assertThat(doc.getResolutionReason()).isEqualTo("operator dismissed");
            assertThat(doc.getVerdict()).isEqualTo("CRITICAL_FAILURE");
            assertThat(doc.getRecommendedActions()).containsExactly("kubectl get pods");
            assertThat(doc.getSeqNoPrimaryTerm().sequenceNumber()).isGreaterThan(versionBefore);
            assertThat(f.count()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("a legacy document without status is treated as PENDING and updated")
    void legacyDocumentWithoutStatusIsPending() {
        withFixture(f -> {
            f.create();
            AiAnalysisDocument legacy = f.stored(ID);
            legacy.setStatus(null);
            f.real().save(legacy);
            assertThat(f.stored(ID).getStatus()).isNull();

            LifecycleUpdateResult result = f.direct().updateStatus(ID, AnalysisStatus.REMEDIATED, T1, "fixed");

            assertThat(result.outcome()).isEqualTo(LifecycleUpdateOutcome.APPLIED);
            assertThat(f.stored(ID).getStatus()).isEqualTo("REMEDIATED");
        });
    }

    @Test
    @DisplayName("a missing document is reported as TARGET_NOT_FOUND and is NOT created")
    void missingDocumentIsNotCreated() {
        withFixture(f -> {
            assertThat(f.count()).isZero();

            LifecycleUpdateResult result = f.direct().updateStatus("ghost-pod-1785406530123", AnalysisStatus.DISMISSED, T1, "r");

            assertThat(result.outcome()).isEqualTo(LifecycleUpdateOutcome.TARGET_NOT_FOUND);
            assertThat(result.currentStatus()).isNull();
            assertThat(f.real().existsById("ghost-pod-1785406530123")).isFalse();
            assertThat(f.count()).isZero();
        });
    }

    @Test
    @DisplayName("a terminal status is never left or replaced; the late analysis event and a replay find the same state")
    void terminalStatusIsPreserved() {
        withFixture(f -> {
            f.direct().updateStatus("late-pod-1785406530123", AnalysisStatus.DISMISSED, T1, "early");   // before the document exists
            assertThat(f.count()).isZero();
            f.create();                                                                                  // the analysis event arrives late
            assertThat(f.stored(ID).getStatus()).isEqualTo("PENDING");

            assertThat(f.direct().updateStatus(ID, AnalysisStatus.DISMISSED, T1, "dismissed").outcome())
                    .isEqualTo(LifecycleUpdateOutcome.APPLIED);
            LifecycleUpdateResult other = f.direct().updateStatus(ID, AnalysisStatus.REMEDIATED, T2, "remediated");
            LifecycleUpdateResult again = f.direct().updateStatus(ID, AnalysisStatus.DISMISSED, T2, "another reason");

            assertThat(other).isEqualTo(new LifecycleUpdateResult(LifecycleUpdateOutcome.REJECTED_TERMINAL, AnalysisStatus.DISMISSED));
            assertThat(again).isEqualTo(new LifecycleUpdateResult(LifecycleUpdateOutcome.ALREADY_APPLIED, AnalysisStatus.DISMISSED));
            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getStatus()).isEqualTo("DISMISSED");
            assertThat(doc.getResolvedAt()).isEqualTo(T1);
            assertThat(doc.getResolutionReason()).isEqualTo("dismissed");

            // the analysis event redelivered afterwards does not revert it either
            assertThat(f.creator().saveIfAbsent(f.analysis(POD, ANALYZED_AT)).name()).isEqualTo("DUPLICATE_IGNORED");
            assertThat(f.stored(ID).getStatus()).isEqualTo("DISMISSED");
        });
    }

    @Test
    @DisplayName("invalid requests (PENDING target, null instant, blank id) do no I/O and change nothing")
    void invalidRequestsDoNoIo() {
        withFixture(f -> {
            f.create();
            SpyRepository spy = new SpyRepository(f.real());
            OpenSearchLifecycleRepositoryAdapter adapter = spy.adapter();

            assertThatThrownBy(() -> adapter.updateStatus(ID, AnalysisStatus.PENDING, T1, "r")).isInstanceOf(InvalidLifecycleEventException.class);
            assertThatThrownBy(() -> adapter.updateStatus(ID, null, T1, "r")).isInstanceOf(InvalidLifecycleEventException.class);
            assertThatThrownBy(() -> adapter.updateStatus(ID, AnalysisStatus.DISMISSED, null, "r")).isInstanceOf(InvalidLifecycleEventException.class);
            assertThatThrownBy(() -> adapter.updateStatus(" ", AnalysisStatus.DISMISSED, T1, "r")).isInstanceOf(InvalidLifecycleEventException.class);

            assertThat(spy.reads.get()).isZero();
            assertThat(spy.writes.get()).isZero();
            assertThat(f.stored(ID).getStatus()).isEqualTo("PENDING");
        });
    }

    // ── real version conflicts ────────────────────────────────────────────────

    @Test
    @DisplayName("Deterministic: a competitor makes the document REMEDIATED between the read and the write; OpenSearch rejects the stale write (409), the adapter re-reads once and the terminal status survives")
    void conflictWithOppositeTerminalStatus() {
        withFixture(f -> {
            f.create();
            SpyRepository spy = new SpyRepository(f.real());
            spy.afterNextRead.set(() -> f.direct().updateStatus(ID, AnalysisStatus.REMEDIATED, T2, "remediated"));
            try (LogCapture logs = new LogCapture(OpenSearchLifecycleRepositoryAdapter.class)) {
                LifecycleUpdateResult result = spy.adapter().updateStatus(ID, AnalysisStatus.DISMISSED, T1, "dismissed");

                assertThat(result).isEqualTo(new LifecycleUpdateResult(LifecycleUpdateOutcome.REJECTED_TERMINAL, AnalysisStatus.REMEDIATED));
                assertThat(logs.events(ch.qos.logback.classic.Level.WARN))
                        .anyMatch(e -> e.getFormattedMessage().contains("terminal status preserved"));
            }
            assertThat(spy.writeFailures).as("the conflict happened on the real server").hasSize(1);
            assertThat(spy.writeFailures.get(0)).isInstanceOf(OptimisticLockingFailureException.class);
            assertThat(spy.reads.get()).as("read, conflict, one re-read").isEqualTo(2);
            assertThat(spy.writes.get()).as("the stale write was attempted once and not repeated").isEqualTo(1);
            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getStatus()).isEqualTo("REMEDIATED");
            assertThat(doc.getResolvedAt()).isEqualTo(T2);
            assertThat(doc.getResolutionReason()).isEqualTo("remediated");
        });
    }

    @Test
    @DisplayName("Deterministic: a competitor applies the SAME status between read and write; the loser reports ALREADY_APPLIED and does not overwrite resolvedAt")
    void conflictWithSameTerminalStatus() {
        withFixture(f -> {
            f.create();
            SpyRepository spy = new SpyRepository(f.real());
            spy.afterNextRead.set(() -> f.direct().updateStatus(ID, AnalysisStatus.DISMISSED, T2, "winner"));

            LifecycleUpdateResult result = spy.adapter().updateStatus(ID, AnalysisStatus.DISMISSED, T1, "loser");

            assertThat(result).isEqualTo(new LifecycleUpdateResult(LifecycleUpdateOutcome.ALREADY_APPLIED, AnalysisStatus.DISMISSED));
            assertThat(spy.writeFailures).hasSize(1).allSatisfy(e -> assertThat(e).isInstanceOf(OptimisticLockingFailureException.class));
            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getResolvedAt()).isEqualTo(T2);
            assertThat(doc.getResolutionReason()).isEqualTo("winner");
        });
    }

    @Test
    @DisplayName("no silent loss: a competitor changes a NON-lifecycle field between read and write; the stale write is rejected, the re-read picks the change up and both changes survive")
    void concurrentNonLifecycleChangeIsNotLost() {
        withFixture(f -> {
            f.create();
            SpyRepository spy = new SpyRepository(f.real());
            spy.afterNextRead.set(() -> touchLabels(f.real(), ID, "competitor-label"));

            LifecycleUpdateResult result = spy.adapter().updateStatus(ID, AnalysisStatus.DISMISSED, T1, "dismissed");

            assertThat(result.outcome()).isEqualTo(LifecycleUpdateOutcome.APPLIED);
            assertThat(spy.writeFailures).hasSize(1);
            assertThat(spy.reads.get()).isEqualTo(2);
            assertThat(spy.writes.get()).isEqualTo(2);
            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getStatus()).isEqualTo("DISMISSED");
            assertThat(doc.getLabels()).containsEntry("competitor-label", "competitor");
        });
    }

    @Test
    @DisplayName("the conflict persists after the single re-read -> TransientPersistenceException, bounded to two reads and two writes, nothing applied and the competitor's changes intact")
    void persistentConflictIsTransientAndBounded() {
        withFixture(f -> {
            f.create();
            SpyRepository spy = new SpyRepository(f.real());
            AtomicInteger touches = new AtomicInteger();
            spy.afterEveryRead = () -> touchLabels(f.real(), ID, "touch-" + touches.incrementAndGet());

            assertThatThrownBy(() -> spy.adapter().updateStatus(ID, AnalysisStatus.DISMISSED, T1, "dismissed"))
                    .isInstanceOf(TransientPersistenceException.class)
                    .hasCauseInstanceOf(OptimisticLockingFailureException.class);

            assertThat(spy.reads.get()).isEqualTo(2);
            assertThat(spy.writes.get()).isEqualTo(2);
            assertThat(spy.writeFailures).hasSize(2);
            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getStatus()).as("no lifecycle change was applied").isEqualTo("PENDING");
            assertThat(doc.getResolvedAt()).isNull();
            assertThat(doc.getLabels()).containsEntry("touch-1", "competitor").containsEntry("touch-2", "competitor");
        });
    }

    // ── real concurrency ──────────────────────────────────────────────────────

    private record RaceResult(LifecycleUpdateResult first, LifecycleUpdateResult second) { }

    private static RaceResult race(Fixture f, SpyRepository spyA, SpyRepository spyB, String id,
                                   AnalysisStatus statusA, AnalysisStatus statusB) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            Callable<LifecycleUpdateResult> a = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return spyA.adapter().updateStatus(id, statusA, T1, "A");
            };
            Callable<LifecycleUpdateResult> b = () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return spyB.adapter().updateStatus(id, statusB, T2, "B");
            };
            Future<LifecycleUpdateResult> fa = pool.submit(a);
            Future<LifecycleUpdateResult> fb = pool.submit(b);
            return new RaceResult(fa.get(30, TimeUnit.SECONDS), fb.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Real threads, 30 documents: two writers race on the same document; exactly one applies, the other is ALREADY_APPLIED or REJECTED_TERMINAL, the final state is the winner's, and no writer fails")
    void twoConcurrentWritersNeverLoseOrRevertAStatus() {
        withFixture(f -> {
            SpyRepository spyA = new SpyRepository(f.real());
            SpyRepository spyB = new SpyRepository(f.real());
            for (int i = 0; i < 30; i++) {
                boolean opposite = i % 2 == 0;
                Instant analyzedAt = ANALYZED_AT.plusMillis(1000L * (i + 1));
                String pod = "race-pod-" + i;
                f.creator().saveIfAbsent(f.analysis(pod, analyzedAt));
                String id = PersistableAnalysis.fromEvent(new AiAnalysisEvent(pod, "ns", "v", "r", List.of(), List.of(), false, "m", analyzedAt, null)).id().value();
                AnalysisStatus statusA = AnalysisStatus.DISMISSED;
                AnalysisStatus statusB = opposite ? AnalysisStatus.REMEDIATED : AnalysisStatus.DISMISSED;

                RaceResult r;
                try {
                    r = race(f, spyA, spyB, id, statusA, statusB);
                } catch (Exception e) {
                    throw new AssertionError("a writer failed on document " + i, e);
                }

                List<LifecycleUpdateOutcome> outcomes = List.of(r.first().outcome(), r.second().outcome());
                assertThat(outcomes.stream().filter(o -> o == LifecycleUpdateOutcome.APPLIED).count())
                        .as("document %d: exactly one writer applies", i).isEqualTo(1);
                LifecycleUpdateOutcome loser = outcomes.stream().filter(o -> o != LifecycleUpdateOutcome.APPLIED).findFirst().orElseThrow();
                assertThat(loser).isEqualTo(opposite ? LifecycleUpdateOutcome.REJECTED_TERMINAL : LifecycleUpdateOutcome.ALREADY_APPLIED);

                boolean aWon = r.first().outcome() == LifecycleUpdateOutcome.APPLIED;
                AiAnalysisDocument doc = f.stored(id);
                assertThat(doc.getStatus()).isEqualTo((aWon ? statusA : statusB).name());
                assertThat(doc.getResolvedAt()).isEqualTo(aWon ? T1 : T2);
                assertThat(doc.getResolutionReason()).isEqualTo(aWon ? "A" : "B");
                assertThat(r.first().currentStatus()).isEqualTo(AnalysisStatus.valueOf(doc.getStatus()));
                assertThat(r.second().currentStatus()).isEqualTo(AnalysisStatus.valueOf(doc.getStatus()));
            }
        });
    }

    /**
     * Forces the interleaving that the natural race above may or may not produce: each writer waits, right after its
     * read and before its write, until the other writer has read too (a barrier in the repository's read hook). Both
     * writes therefore carry the same {@code _seq_no}/{@code _primary_term}; OpenSearch accepts the first and rejects
     * the second with a real 409. The loser's single re-read is not held (the hook is used once) and sees the
     * winner's terminal status. Which writer wins is not determined and is not asserted.
     */
    @Test
    @DisplayName("Two writers that read the same version (10 documents): OpenSearch accepts exactly one write and rejects the other "
            + "with a real version conflict; the loser re-reads once, writes nothing more and reports ALREADY_APPLIED or REJECTED_TERMINAL")
    void twoWritersReadingTheSameVersionProduceExactlyOneRealConflict() {
        withFixture(f -> {
            SpyRepository spyA = new SpyRepository(f.real());
            SpyRepository spyB = new SpyRepository(f.real());
            for (int i = 0; i < 10; i++) {
                boolean opposite = i % 2 == 0;
                Instant analyzedAt = ANALYZED_AT.plusMillis(1000L * (i + 1));
                String pod = "same-version-pod-" + i;
                f.creator().saveIfAbsent(f.analysis(pod, analyzedAt));
                String id = PersistableAnalysis.fromEvent(new AiAnalysisEvent(pod, "ns", "v", "r", List.of(), List.of(), false, "m", analyzedAt, null)).id().value();
                AnalysisStatus statusA = AnalysisStatus.DISMISSED;
                AnalysisStatus statusB = opposite ? AnalysisStatus.REMEDIATED : AnalysisStatus.DISMISSED;

                CyclicBarrier bothRead = new CyclicBarrier(2);
                Runnable awaitTheOtherRead = () -> {
                    try {
                        bothRead.await(30, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IllegalStateException("the other writer did not complete its read", e);
                    }
                };
                spyA.afterNextRead.set(awaitTheOtherRead);
                spyB.afterNextRead.set(awaitTheOtherRead);
                int readsBefore = spyA.reads.get() + spyB.reads.get();
                int writesBefore = spyA.writes.get() + spyB.writes.get();
                int failuresBefore = spyA.writeFailures.size() + spyB.writeFailures.size();

                RaceResult r;
                try {
                    r = race(f, spyA, spyB, id, statusA, statusB);
                } catch (Exception e) {
                    throw new AssertionError("a writer failed on document " + i, e);
                }

                List<Throwable> newFailures = new ArrayList<>(spyA.writeFailures);
                newFailures.addAll(spyB.writeFailures);
                assertThat(newFailures.size() - failuresBefore)
                        .as("document %d: exactly one stale write rejected by OpenSearch", i).isEqualTo(1);
                assertThat(spyA.writes.get() + spyB.writes.get() - writesBefore)
                        .as("document %d: the winner's write and the loser's rejected write, nothing else", i).isEqualTo(2);
                assertThat(spyA.reads.get() + spyB.reads.get() - readsBefore)
                        .as("document %d: one read per writer plus the loser's single re-read", i).isEqualTo(3);
                assertThat(newFailures.subList(failuresBefore, newFailures.size()))
                        .allSatisfy(e -> assertThat(e).isInstanceOf(OptimisticLockingFailureException.class));

                List<LifecycleUpdateOutcome> outcomes = List.of(r.first().outcome(), r.second().outcome());
                assertThat(outcomes.stream().filter(o -> o == LifecycleUpdateOutcome.APPLIED).count())
                        .as("document %d: exactly one writer applies", i).isEqualTo(1);
                LifecycleUpdateOutcome loser = outcomes.stream().filter(o -> o != LifecycleUpdateOutcome.APPLIED).findFirst().orElseThrow();
                assertThat(loser).isEqualTo(opposite ? LifecycleUpdateOutcome.REJECTED_TERMINAL : LifecycleUpdateOutcome.ALREADY_APPLIED);
                boolean aWon = r.first().outcome() == LifecycleUpdateOutcome.APPLIED;
                AiAnalysisDocument doc = f.stored(id);
                assertThat(doc.getStatus()).isEqualTo((aWon ? statusA : statusB).name());
                assertThat(doc.getResolvedAt()).isEqualTo(aWon ? T1 : T2);
                assertThat(doc.getResolutionReason()).isEqualTo(aWon ? "A" : "B");
                assertThat(r.first().currentStatus()).isEqualTo(AnalysisStatus.valueOf(doc.getStatus()));
                assertThat(r.second().currentStatus()).isEqualTo(AnalysisStatus.valueOf(doc.getStatus()));
            }
        });
    }

    // ── REST path: save(AnalysisLifecycle) ────────────────────────────────────

    @Test
    @DisplayName("save(): a normal dismissal is persisted")
    void saveDismissal() {
        withFixture(f -> {
            f.create();
            AnalysisLifecycle lifecycle = f.direct().findById(ID).orElseThrow();
            lifecycle.dismiss("operator dismissed", LocalDateTime.of(2026, 7, 30, 10, 20));

            f.direct().save(lifecycle);

            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getStatus()).isEqualTo("DISMISSED");
            assertThat(doc.getResolvedAt()).isEqualTo(Instant.parse("2026-07-30T10:20:00Z"));
            assertThat(doc.getResolutionReason()).isEqualTo("operator dismissed");
        });
    }

    @Test
    @DisplayName("the status became terminal after the service read the document; save() raises AnalysisAlreadyResolvedException (HTTP 409) and writes nothing")
    void saveAfterTheStatusBecameTerminal() {
        withFixture(f -> {
            f.create();
            AnalysisLifecycle stale = f.direct().findById(ID).orElseThrow();       // the service's read: PENDING
            f.direct().updateStatus(ID, AnalysisStatus.REMEDIATED, T2, "remediated");
            stale.dismiss("too late", LocalDateTime.of(2026, 7, 30, 10, 20));

            assertThatThrownBy(() -> f.direct().save(stale))
                    .isInstanceOfSatisfying(AnalysisAlreadyResolvedException.class,
                            e -> assertThat(e.getCurrentStatus()).isEqualTo("REMEDIATED"));

            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getStatus()).isEqualTo("REMEDIATED");
            assertThat(doc.getResolvedAt()).isEqualTo(T2);
        });
    }

    @Test
    @DisplayName("With a real conflict: the terminal status is written between save()'s read and write; the stale write is rejected by OpenSearch and save() re-reads and raises AnalysisAlreadyResolvedException")
    void saveRacingWithATerminalWriter() {
        withFixture(f -> {
            f.create();
            AnalysisLifecycle lifecycle = f.direct().findById(ID).orElseThrow();
            lifecycle.dismiss("operator dismissed", LocalDateTime.of(2026, 7, 30, 10, 20));
            SpyRepository spy = new SpyRepository(f.real());
            spy.afterNextRead.set(() -> f.direct().updateStatus(ID, AnalysisStatus.REMEDIATED, T2, "remediated"));

            assertThatThrownBy(() -> spy.adapter().save(lifecycle)).isInstanceOf(AnalysisAlreadyResolvedException.class);

            assertThat(spy.writeFailures).hasSize(1).allSatisfy(e -> assertThat(e).isInstanceOf(OptimisticLockingFailureException.class));
            assertThat(spy.writes.get()).isEqualTo(1);
            assertThat(f.stored(ID).getStatus()).isEqualTo("REMEDIATED");
        });
    }

    @Test
    @DisplayName("the document disappeared after the service read it; save() raises AnalysisNotFoundException (HTTP 404) and creates nothing")
    void saveAfterTheDocumentDisappeared() {
        withFixture(f -> {
            f.create();
            AnalysisLifecycle stale = f.direct().findById(ID).orElseThrow();
            f.real().deleteById(ID);
            stale.dismiss("too late", LocalDateTime.of(2026, 7, 30, 10, 20));

            assertThatThrownBy(() -> f.direct().save(stale)).isInstanceOf(AnalysisNotFoundException.class);

            assertThat(f.real().existsById(ID)).isFalse();
            assertThat(f.count()).isZero();
        });
    }

    @Test
    @DisplayName("save(): a conflict that persists after the single re-read is transient and bounded")
    void savePersistentConflict() {
        withFixture(f -> {
            f.create();
            AnalysisLifecycle lifecycle = f.direct().findById(ID).orElseThrow();
            lifecycle.dismiss("r", LocalDateTime.of(2026, 7, 30, 10, 20));
            SpyRepository spy = new SpyRepository(f.real());
            AtomicInteger touches = new AtomicInteger();
            spy.afterEveryRead = () -> touchLabels(f.real(), ID, "touch-" + touches.incrementAndGet());

            assertThatThrownBy(() -> spy.adapter().save(lifecycle)).isInstanceOf(TransientPersistenceException.class);

            assertThat(spy.reads.get()).isEqualTo(2);
            assertThat(spy.writes.get()).isEqualTo(2);
            assertThat(f.stored(ID).getStatus()).isEqualTo("PENDING");
        });
    }

    // ── the lifecycle listener on the real adapter ────────────────────────────

    @Test
    @DisplayName("an event for a document that does not exist yet fails transiently and creates nothing; replayed after the analysis exists it applies")
    void outOfOrderEventThenReplay() {
        withFixture(f -> {
            com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisLifecycleConsumer consumer =
                    new com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisLifecycleConsumer(f.direct());
            com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent event = new com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent(
                    ID, POD, "chaos-validation", "PENDING", "DISMISSED", "operator dismissed", T1, "LIFECYCLE_CHANGE");

            assertThatThrownBy(() -> consumer.onLifecycleEvent(event))
                    .isInstanceOf(com.platform.analyzer.domain.exception.LifecycleTargetNotFoundException.class);
            assertThat(f.real().existsById(ID)).isFalse();
            assertThat(f.count()).isZero();

            f.create();                              // the analysis event is stored late
            consumer.onLifecycleEvent(event);        // explicit replay of the same record

            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getStatus()).isEqualTo("DISMISSED");
            assertThat(doc.getResolvedAt()).isEqualTo(T1);
            consumer.onLifecycleEvent(event);        // a second replay changes nothing
            assertThat(f.stored(ID).getResolvedAt()).isEqualTo(T1);
            assertThat(f.count()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("after a REST dismissal, the lifecycle event it publishes is ALREADY_APPLIED and resolvedAt written by REST is preserved")
    void restDismissalEchoDoesNotRewriteResolvedAt() {
        withFixture(f -> {
            f.create();
            AnalysisLifecycle lifecycle = f.direct().findById(ID).orElseThrow();
            lifecycle.dismiss("operator dismissed", LocalDateTime.of(2026, 7, 30, 10, 20));
            f.direct().save(lifecycle);
            Instant restResolvedAt = f.stored(ID).getResolvedAt();
            assertThat(restResolvedAt).isEqualTo(Instant.parse("2026-07-30T10:20:00Z"));

            com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent echo =
                    com.platform.analyzer.domain.model.event.AnalysisLifecycleEvent.dismissed(lifecycle);
            new com.platform.analyzer.infrastructure.adapter.inbound.messaging.AnalysisLifecycleConsumer(f.direct()).onLifecycleEvent(echo);

            AiAnalysisDocument doc = f.stored(ID);
            assertThat(doc.getStatus()).isEqualTo("DISMISSED");
            assertThat(doc.getResolvedAt()).as("the event's own instant (now) must not replace the REST one").isEqualTo(restResolvedAt);
        });
    }
}
