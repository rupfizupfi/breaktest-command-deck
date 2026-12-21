package ch.rupfizupfi.deck.testrunner;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import ch.rupfizupfi.deck.data.RunStatus;
import ch.rupfizupfi.deck.data.TestResult;
import ch.rupfizupfi.deck.data.TestResultRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestResultStatusPersisterTest {

    private static final long RESULT_ID = 42L;

    private TestResultRepository repository;
    private TestResult result;
    /** What each {@code save} carried, copied at the call: the entity is mutated in place. */
    private final List<Saved> saves = new ArrayList<>();

    private final ListAppender<ILoggingEvent> log = new ListAppender<>();
    private final Logger persisterLogger = (Logger) LoggerFactory.getLogger(TestResultStatusPersister.class);

    private record Saved(RunStatus status, String document) {
    }

    @BeforeEach
    void stubRepository() {
        repository = mock(TestResultRepository.class);
        result = new TestResult();
        when(repository.findById(RESULT_ID)).thenReturn(Optional.of(result));
        doAnswer(invocation -> {
            TestResult saved = invocation.getArgument(0);
            saves.add(new Saved(saved.runStatus, saved.interruptionLog));
            return saved;
        }).when(repository).save(any());

        log.start();
        persisterLogger.addAppender(log);
    }

    @AfterEach
    void detachLog() {
        persisterLogger.detachAppender(log);
    }

    private TestResultStatusPersister persister(TestResultStatusPersister.Scheduler scheduler, IntSupplier gapCount,
                                                LongSupplier droppedSampleCount) {
        return new TestResultStatusPersister(RESULT_ID, repository, new ObjectMapper(), scheduler,
                new RecoveryGates(10_000, List.of(1_000L), 60_000, 30_000, 100, 0.02, 2, 1_000, true, 100, 10, 1_000),
                gapCount, droppedSampleCount);
    }

    private TestResultStatusPersister inline(IntSupplier gapCount, LongSupplier droppedSampleCount) {
        return persister(new ManualScheduler(true), gapCount, droppedSampleCount);
    }

    private static TestStateMachine.TransitionRecord record(TestState from, TestState to) {
        return new TestStateMachine.TransitionRecord(1, from, to, System.currentTimeMillis(), "test", null);
    }

    private static TestStateMachine.TransitionRecord record(long seq, TestState from, TestState to) {
        return new TestStateMachine.TransitionRecord(seq, from, to, seq * 1_000, "step " + seq, null);
    }

    /**
     * The write thread, driven by hand: {@code execute} queues (or, inline, runs at once), and
     * {@code schedule} records the delay instead of sleeping it.
     */
    static final class ManualScheduler implements TestResultStatusPersister.Scheduler {
        private final boolean inline;
        final Deque<Runnable> ready = new ArrayDeque<>();
        final Deque<Runnable> delayed = new ArrayDeque<>();
        final List<Duration> delays = new ArrayList<>();
        private final Map<Long, Long> claims = new HashMap<>();
        private long nextClaim;
        boolean rejecting;

        ManualScheduler(boolean inline) {
            this.inline = inline;
        }

        @Override
        public void execute(Runnable task) {
            if (rejecting) {
                throw new RejectedExecutionException("shut down");
            }
            if (inline) {
                task.run();
            } else {
                ready.add(task);
            }
        }

        @Override
        public void schedule(Runnable task, Duration delay) {
            if (rejecting) {
                throw new RejectedExecutionException("shut down");
            }
            delays.add(delay);
            delayed.add(task);
        }

        @Override
        public long claim(long testResultId) {
            claims.put(testResultId, ++nextClaim);
            return nextClaim;
        }

        @Override
        public boolean holdsClaim(long testResultId, long claim) {
            return claims.getOrDefault(testResultId, claim) == claim;
        }

        void runReady() {
            while (!ready.isEmpty()) {
                ready.poll().run();
            }
        }

        /** Fires the oldest pending retry as if its delay had passed. */
        boolean fireRetry() {
            Runnable retry = delayed.poll();
            if (retry == null) {
                return false;
            }
            retry.run();
            runReady();
            return true;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> transitionTargets(String document) {
        Map<String, Object> parsed = new ObjectMapper().readValue(document, Map.class);
        return ((List<Map<String, Object>>) parsed.get("transitions")).stream()
                .map(t -> (String) t.get("to"))
                .toList();
    }

    private long count(Level level) {
        return log.list.stream().filter(e -> e.getLevel() == level).count();
    }

    @ParameterizedTest
    @EnumSource(value = TestState.class, names = {"FINISHED", "IDLE"}, mode = EnumSource.Mode.EXCLUDE)
    void everyStateMapsToItsRunStatus(TestState state) {
        // Exhaustive switch, no default: a new TestState fails compilation here until its
        // RunStatus mapping is decided. FINISHED and IDLE have dedicated tests below.
        RunStatus expected = switch (state) {
            case STARTING, RUNNING, RESUMING, STOPPING -> RunStatus.IN_PROGRESS;
            case SENSOR_LOST, SAFE_HOLD -> RunStatus.INTERRUPTED;
            case ABORTED -> RunStatus.ABORTED;
            case FAULT -> RunStatus.FAULT;
            case FINISHED, IDLE -> throw new IllegalStateException("covered by dedicated tests");
        };

        inline(() -> 0, () -> 0).onTransition(record(TestState.IDLE, state));

        verify(repository).save(result);
        assertThat(result.runStatus).isEqualTo(expected);
        assertThat(result.interruptionLog).contains(state.name());
    }

    @Test
    void finishedWithoutGapsIsCompleted() {
        inline(() -> 0, () -> 0).onTransition(record(TestState.STOPPING, TestState.FINISHED));
        assertThat(result.runStatus).isEqualTo(RunStatus.COMPLETED);
    }

    @Test
    void finishedWithGapsIsCompletedWithGaps() {
        inline(() -> 3, () -> 0).onTransition(record(TestState.STOPPING, TestState.FINISHED));
        assertThat(result.runStatus).isEqualTo(RunStatus.COMPLETED_WITH_GAPS);
    }

    @Test
    void gapVerdictIsDecidedAtTransitionTimeNotAtPersistTime() {
        AtomicInteger gaps = new AtomicInteger(1);
        ManualScheduler deferred = new ManualScheduler(false);

        persister(deferred, gaps::get, () -> 0).onTransition(record(TestState.STOPPING, TestState.FINISHED));
        gaps.set(0);
        deferred.runReady();

        assertThat(result.runStatus).isEqualTo(RunStatus.COMPLETED_WITH_GAPS);
    }

    @Test
    void idleLeavesTheStoredRunStatusUntouched() {
        result.runStatus = RunStatus.COMPLETED;

        inline(() -> 0, () -> 0).onTransition(record(null, TestState.IDLE));

        verify(repository).save(result);
        assertThat(result.runStatus).isEqualTo(RunStatus.COMPLETED);
        assertThat(result.interruptionLog).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void interruptionLogIsAVersionedDocumentCarryingGatesAllTransitionsAndGapCount() {
        // These field names are the persisted schema.
        TestResultStatusPersister persister = inline(() -> 5, () -> 0);
        persister.onTransition(new TestStateMachine.TransitionRecord(
                1, TestState.IDLE, TestState.STARTING, 1_000L, "operator start", "operator-1"));
        persister.onTransition(new TestStateMachine.TransitionRecord(
                2, TestState.STARTING, TestState.RUNNING, 2_000L, "ramp done", null));

        Map<String, Object> document = new ObjectMapper().readValue(result.interruptionLog, Map.class);

        // Number.longValue(): the mapper may return Integer or Long for an untyped document.
        assertThat(((Number) document.get("schema")).longValue()).isEqualTo(2);
        assertThat(((Number) document.get("gapCount")).longValue()).isEqualTo(5);

        // The gates keep the record interpretable after the deployment's configuration changes.
        Map<String, Object> gates = (Map<String, Object>) document.get("gates");
        assertThat(gates).containsKeys("reconnectWindowMillis", "backoffMillis",
                "safeHoldTimeoutMillis", "maxHoldForResumeMillis", "plausibilityGateMillis",
                "driftFraction", "maxLossesPerRun", "minEnvelopeNewton", "resumeEnabled",
                "maxSampleIntervalMillis", "plausibilityGateMinSamples", "maxFrozenMillis");
        assertThat(((Number) gates.get("reconnectWindowMillis")).longValue()).isEqualTo(10_000);
        assertThat(gates.get("resumeEnabled")).isEqualTo(true);

        // Both transitions accumulated, in order - the document is rewritten whole each time.
        List<Map<String, Object>> transitions = (List<Map<String, Object>>) document.get("transitions");
        assertThat(transitions).hasSize(2);
        Map<String, Object> first = transitions.get(0);
        assertThat(((Number) first.get("seq")).longValue()).isEqualTo(1);
        assertThat(first.get("from")).isEqualTo("IDLE");
        assertThat(first.get("to")).isEqualTo("STARTING");
        assertThat(((Number) first.get("at")).longValue()).isEqualTo(1_000);
        assertThat(first.get("reason")).isEqualTo("operator start");
        assertThat(first.get("actor")).isEqualTo("operator-1");
        Map<String, Object> second = transitions.get(1);
        assertThat(((Number) second.get("seq")).longValue()).isEqualTo(2);
        assertThat(second.get("from")).isEqualTo("STARTING");
        assertThat(second.get("to")).isEqualTo("RUNNING");
        assertThat(second.get("actor")).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void theDropsTheDriverAbsorbedAreRecordedBesideTheGapCount() {
        inline(() -> 0, () -> 17L).onTransition(record(TestState.STOPPING, TestState.FINISHED));

        Map<String, Object> document = new ObjectMapper().readValue(result.interruptionLog, Map.class);

        assertThat(((Number) document.get("droppedSampleCount")).longValue()).isEqualTo(17);
        assertThat(((Number) document.get("schema")).longValue()).isEqualTo(2);
        // Recorded, never judged: drops without a gap still complete clean.
        assertThat(result.runStatus).isEqualTo(RunStatus.COMPLETED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aStreamThatDroppedNothingWritesZeroRatherThanOmittingTheField() {
        inline(() -> 0, () -> 0).onTransition(record(TestState.RUNNING, TestState.SENSOR_LOST));

        Map<String, Object> document = new ObjectMapper().readValue(result.interruptionLog, Map.class);

        assertThat(document).containsKey("droppedSampleCount");
        assertThat(((Number) document.get("droppedSampleCount")).longValue()).isZero();
    }

    @Test
    void rejectedExecutorNeverEscapesOnTransition() {
        ManualScheduler shutDown = new ManualScheduler(true);
        shutDown.rejecting = true;

        assertThatCode(() -> persister(shutDown, () -> 0, () -> 0)
                .onTransition(record(TestState.RUNNING, TestState.ABORTED)))
                .doesNotThrowAnyException();

        verify(repository, never()).save(any());
    }

    // ---- the database link is down (OQ-61) ---------------------------------------------------

    @Test
    void aRepositoryThatAlwaysFailsNeverThrowsOnTheCallerAndKeepsEveryTransition() {
        when(repository.findById(RESULT_ID)).thenThrow(new DataAccessResourceFailureException("link down"));
        ManualScheduler writer = new ManualScheduler(false);
        TestResultStatusPersister persister = persister(writer, () -> 0, () -> 0);

        // Each transition is followed by the write thread's turn, as on the bench.
        assertThatCode(() -> {
            persister.onTransition(record(1, TestState.IDLE, TestState.STARTING));
            writer.runReady();
            persister.onTransition(record(2, TestState.STARTING, TestState.RUNNING));
            writer.runReady();
            persister.onTransition(record(3, TestState.RUNNING, TestState.STOPPING));
            writer.runReady();
            persister.onTransition(record(4, TestState.STOPPING, TestState.FINISHED));
            writer.runReady();
            for (int i = 0; i < 6; i++) {
                writer.fireRetry();
            }
        }).doesNotThrowAnyException();

        verify(repository, never()).save(any());
        assertThat(transitionTargets(persister.pendingDocument()))
                .containsExactly("STARTING", "RUNNING", "STOPPING", "FINISHED");
        // Still retrying, one retry at a time, backing off to the cap and staying there.
        assertThat(writer.delayed).hasSize(1);
        assertThat(writer.delays).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2),
                Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(60), Duration.ofSeconds(60),
                Duration.ofSeconds(60));
        assertThat(count(Level.WARN)).as("one warning per outage, not per attempt").isEqualTo(1);
        assertThat(count(Level.ERROR)).isZero();
    }

    /** A database that hangs rather than refuses: the caller thread hands off and returns. */
    @Test
    void aHungRepositoryNeverBlocksTheCaller() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        when(repository.findById(RESULT_ID)).thenAnswer(invocation -> {
            entered.countDown();
            release.await();
            throw new DataAccessResourceFailureException("connection timeout");
        });
        StatusPersistScheduler scheduler = new StatusPersistScheduler(200);
        try {
            TestResultStatusPersister persister = persister(scheduler, () -> 0, () -> 0);
            persister.onTransition(record(1, TestState.IDLE, TestState.STARTING));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                persister.onTransition(record(2, TestState.STARTING, TestState.RUNNING));
                persister.onTransition(record(3, TestState.RUNNING, TestState.SENSOR_LOST));
                persister.onTransition(record(4, TestState.SENSOR_LOST, TestState.FAULT));
            });
            assertThat(transitionTargets(persister.pendingDocument()))
                    .containsExactly("STARTING", "RUNNING", "SENSOR_LOST", "FAULT");
        } finally {
            release.countDown();
            scheduler.stop();
        }
    }

    static Stream<Arguments> terminalOutcomes() {
        return Stream.of(
                Arguments.of(TestState.STOPPING, TestState.FINISHED, 0, RunStatus.COMPLETED),
                Arguments.of(TestState.STOPPING, TestState.FINISHED, 2, RunStatus.COMPLETED_WITH_GAPS),
                Arguments.of(TestState.SENSOR_LOST, TestState.ABORTED, 0, RunStatus.ABORTED),
                Arguments.of(TestState.SENSOR_LOST, TestState.FAULT, 0, RunStatus.FAULT));
    }

    @ParameterizedTest
    @MethodSource("terminalOutcomes")
    void aRecoveredLinkWritesTheFinalStatusWithTheFullDocument(TestState before, TestState terminal, int gaps,
                                                                RunStatus expected) {
        // Down for every transition's own attempt and the first retry; back on the second retry.
        AtomicInteger failuresLeft = new AtomicInteger(5);
        when(repository.findById(RESULT_ID)).thenAnswer(invocation -> {
            if (failuresLeft.getAndDecrement() > 0) {
                throw new DataAccessResourceFailureException("link down");
            }
            return Optional.of(result);
        });
        ManualScheduler writer = new ManualScheduler(false);
        TestResultStatusPersister persister = persister(writer, () -> gaps, () -> 0);

        persister.onTransition(record(1, TestState.IDLE, TestState.STARTING));
        writer.runReady();
        persister.onTransition(record(2, TestState.STARTING, TestState.RUNNING));
        writer.runReady();
        persister.onTransition(record(3, TestState.RUNNING, before));
        writer.runReady();
        persister.onTransition(record(4, before, terminal));
        writer.runReady();
        assertThat(saves).isEmpty();

        while (writer.fireRetry()) {
            // Until no retry is left pending.
        }

        assertThat(saves).hasSize(1);
        Saved landed = saves.getLast();
        assertThat(landed.status()).isEqualTo(expected);
        assertThat(transitionTargets(landed.document()))
                .containsExactly("STARTING", "RUNNING", before.name(), terminal.name());
        assertThat(persister.pendingDocument()).isNull();
        assertThat(count(Level.WARN)).isEqualTo(1);
        assertThat(count(Level.INFO)).as("the recovery is logged once").isEqualTo(1);

        // Nothing stale is left to land on top of it.
        assertThat(writer.delayed).isEmpty();
        assertThat(writer.ready).isEmpty();
        assertThat(result.runStatus).isEqualTo(expected);
    }

    /**
     * The terminal transition arrives while an older document's write is failing: the retry must
     * write the newer one, never put the older one back over it.
     */
    @Test
    void aFailedWriteNeverRegressesANewerTransitionThatArrivedDuringIt() {
        ManualScheduler writer = new ManualScheduler(false);
        TestResultStatusPersister persister = persister(writer, () -> 0, () -> 0);
        AtomicInteger calls = new AtomicInteger();
        when(repository.findById(RESULT_ID)).thenAnswer(invocation -> {
            if (calls.getAndIncrement() == 0) {
                // Concurrently, on the run's thread, while this attempt is in flight.
                persister.onTransition(record(3, TestState.STOPPING, TestState.FINISHED));
                throw new DataAccessResourceFailureException("link down");
            }
            return Optional.of(result);
        });

        persister.onTransition(record(1, TestState.IDLE, TestState.STARTING));
        persister.onTransition(record(2, TestState.STARTING, TestState.STOPPING));
        writer.runReady();
        while (writer.fireRetry()) {
            // Drain.
        }

        assertThat(saves).isNotEmpty();
        for (Saved saved : saves) {
            assertThat(saved.status()).isEqualTo(RunStatus.COMPLETED);
            assertThat(transitionTargets(saved.document())).containsExactly("STARTING", "STOPPING", "FINISHED");
        }
        assertThat(result.runStatus).isEqualTo(RunStatus.COMPLETED);
    }

    @Test
    void transitionsQueuedBehindASlowWriteCoalesceIntoTheNewestDocument() {
        ManualScheduler writer = new ManualScheduler(false);
        TestResultStatusPersister persister = persister(writer, () -> 0, () -> 0);

        persister.onTransition(record(1, TestState.IDLE, TestState.STARTING));
        persister.onTransition(record(2, TestState.STARTING, TestState.RUNNING));
        persister.onTransition(record(3, TestState.RUNNING, TestState.STOPPING));
        writer.runReady();

        assertThat(saves).hasSize(1);
        assertThat(transitionTargets(saves.getFirst().document())).containsExactly("STARTING", "RUNNING", "STOPPING");
    }

    @Test
    void aMissingRowIsDroppedNotRetried() {
        when(repository.findById(RESULT_ID)).thenReturn(Optional.empty());
        ManualScheduler writer = new ManualScheduler(false);
        TestResultStatusPersister persister = persister(writer, () -> 0, () -> 0);

        persister.onTransition(record(1, TestState.RUNNING, TestState.FINISHED));
        writer.runReady();

        verify(repository, never()).save(any());
        assertThat(writer.delayed).isEmpty();
        assertThat(persister.pendingDocument()).isNull();
    }

    /** Found missing once the link is back: dropped, and never reported as written. */
    @Test
    void aRowFoundMissingAfterAnOutageIsDroppedNotReportedAsWritten() {
        when(repository.findById(RESULT_ID))
                .thenThrow(new DataAccessResourceFailureException("link down"))
                .thenReturn(Optional.empty());
        ManualScheduler writer = new ManualScheduler(false);
        TestResultStatusPersister persister = persister(writer, () -> 0, () -> 0);

        persister.onTransition(record(1, TestState.RUNNING, TestState.FINISHED));
        writer.runReady();
        assertThat(writer.fireRetry()).isTrue();

        verify(repository, never()).save(any());
        assertThat(writer.delayed).as("not retried").isEmpty();
        assertThat(persister.pendingDocument()).isNull();
        assertThat(count(Level.INFO)).as("no recovery is reported for a dropped write").isZero();
        assertThat(log.list).anyMatch(e -> e.getLevel() == Level.ERROR
                && e.getFormattedMessage().contains("is gone"));
    }

    // ---- the same result run again ------------------------------------------------------------

    /**
     * Run A's terminal write is in backoff when run B of the same result starts; A's retry must never
     * put A's run back over B's, whether it fires during B or after B ended.
     */
    @Test
    void anOlderRunStillRetryingNeverOverwritesTheNewerRunOfTheSameResult() {
        AtomicBoolean linkDown = new AtomicBoolean(true);
        when(repository.findById(RESULT_ID)).thenAnswer(invocation -> {
            if (linkDown.get()) {
                throw new DataAccessResourceFailureException("link down");
            }
            return Optional.of(result);
        });
        ManualScheduler writer = new ManualScheduler(false);

        TestResultStatusPersister runA = persister(writer, () -> 0, () -> 0);
        runA.onTransition(record(1, TestState.IDLE, TestState.STARTING));
        runA.onTransition(record(2, TestState.STARTING, TestState.RUNNING));
        runA.onTransition(record(3, TestState.RUNNING, TestState.STOPPING));
        runA.onTransition(record(4, TestState.STOPPING, TestState.FINISHED));
        writer.runReady();
        assertThat(runA.pendingDocument()).as("A's terminal write is in backoff").isNotNull();
        assertThat(writer.delayed).hasSize(1);

        linkDown.set(false);
        TestResultStatusPersister runB = persister(writer, () -> 0, () -> 0);
        runB.onTransition(record(1, TestState.IDLE, TestState.STARTING));
        writer.runReady();

        // A's retry fires mid-run B.
        assertThat(writer.fireRetry()).isTrue();
        assertThat(result.runStatus).isEqualTo(RunStatus.IN_PROGRESS);
        assertThat(transitionTargets(result.interruptionLog)).containsExactly("STARTING");

        runB.onTransition(record(2, TestState.STARTING, TestState.RUNNING));
        runB.onTransition(record(3, TestState.RUNNING, TestState.SENSOR_LOST));
        runB.onTransition(record(4, TestState.SENSOR_LOST, TestState.FAULT));
        writer.runReady();
        while (writer.fireRetry()) {
            // Drain anything either run left.
        }

        assertThat(saves).isNotEmpty().noneMatch(saved -> saved.status() == RunStatus.COMPLETED);
        Saved last = saves.getLast();
        assertThat(last.status()).isEqualTo(RunStatus.FAULT);
        assertThat(transitionTargets(last.document()))
                .containsExactly("STARTING", "RUNNING", "SENSOR_LOST", "FAULT");
        assertThat(result.runStatus).isEqualTo(RunStatus.FAULT);
        assertThat(result.interruptionLog).isEqualTo(last.document());
        assertThat(runA.pendingDocument()).as("A stops retrying once superseded").isNull();
        assertThat(writer.delayed).isEmpty();
        assertThat(log.list).anyMatch(e -> e.getLevel() == Level.WARN
                && e.getFormattedMessage().contains("a newer run of that result has started"));
    }

    /** A's retry fires only after run B of the same result has already ended. */
    @Test
    void anOlderRunsRetryAfterTheNewerRunEndedLeavesTheNewerOutcome() {
        AtomicBoolean linkDown = new AtomicBoolean(true);
        when(repository.findById(RESULT_ID)).thenAnswer(invocation -> {
            if (linkDown.get()) {
                throw new DataAccessResourceFailureException("link down");
            }
            return Optional.of(result);
        });
        ManualScheduler writer = new ManualScheduler(false);

        TestResultStatusPersister runA = persister(writer, () -> 0, () -> 0);
        runA.onTransition(record(1, TestState.STOPPING, TestState.FINISHED));
        writer.runReady();

        linkDown.set(false);
        TestResultStatusPersister runB = persister(writer, () -> 0, () -> 0);
        runB.onTransition(record(1, TestState.IDLE, TestState.STARTING));
        writer.runReady();
        runB.onTransition(record(2, TestState.STARTING, TestState.ABORTED));
        writer.runReady();
        assertThat(writer.fireRetry()).isTrue();

        assertThat(saves).hasSize(2);
        assertThat(result.runStatus).isEqualTo(RunStatus.ABORTED);
        assertThat(transitionTargets(result.interruptionLog)).containsExactly("STARTING", "ABORTED");
        assertThat(runA.pendingDocument()).isNull();
    }

    @Test
    void aRetryRefusedAtShutdownIsLoggedAndNeverEscapes() {
        when(repository.findById(RESULT_ID)).thenThrow(new DataAccessResourceFailureException("link down"));
        ManualScheduler writer = new ManualScheduler(false);
        TestResultStatusPersister persister = persister(writer, () -> 0, () -> 0);

        persister.onTransition(record(1, TestState.STOPPING, TestState.FINISHED));
        Runnable flush = writer.ready.poll();
        writer.rejecting = true;

        assertThatCode(flush::run).doesNotThrowAnyException();
        assertThat(log.list).anyMatch(e -> e.getLevel() == Level.ERROR
                && e.getFormattedMessage().contains("next boot marks the run ABORTED if an earlier status")
                && e.getFormattedMessage().contains("otherwise the row keeps its status from before the run"));
    }
}
