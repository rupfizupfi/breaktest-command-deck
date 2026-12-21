package ch.rupfizupfi.deck.device.api.support;

import ch.rupfizupfi.deck.device.api.DriveClosePendingException;
import ch.rupfizupfi.deck.device.api.DriveCommunicationException;
import ch.rupfizupfi.deck.device.api.DriveDeadlineException;
import ch.rupfizupfi.deck.device.api.DriveLane;
import ch.rupfizupfi.deck.device.api.StaleStopEpochException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The scheduler against a fake transport: each transaction records its name and sleeps its latency
 * on the I/O thread. Latencies are large against scheduling jitter and the slack is 250 ms, so the
 * timing bounds hold on a loaded 2-vCPU runner without a retry while still telling one transaction
 * in flight (bound 550 ms) from seven (1050 ms).
 */
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TransactionSchedulerTest {

    private static final long SLOW = 150;
    private static final long SLACK = 250;

    private static final LaneDeadlines GENEROUS = LaneDeadlines.of(Duration.ofSeconds(2), Duration.ofSeconds(2),
            Duration.ofSeconds(2), Duration.ofSeconds(2));

    private final List<String> sent = new CopyOnWriteArrayList<>();
    private final List<TransactionScheduler> opened = new ArrayList<>();

    @AfterEach
    void closeAll() {
        opened.forEach(TransactionScheduler::close);
    }

    private TransactionScheduler scheduler(LaneDeadlines deadlines) {
        var scheduler = new TransactionScheduler("test-io", deadlines);
        opened.add(scheduler);
        return scheduler;
    }

    private TransactionScheduler scheduler(LaneDeadlines deadlines, Runnable lastAct) {
        var scheduler = new TransactionScheduler("test-io", deadlines, lastAct);
        opened.add(scheduler);
        return scheduler;
    }

    private static void awaitTerminated(TransactionScheduler scheduler) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!scheduler.isTerminated() && System.nanoTime() < deadline) {
            sleep(10);
        }
        assertThat(scheduler.isTerminated()).as("the I/O thread ended").isTrue();
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void sneakyThrow(Throwable t) throws E {
        throw (E) t;
    }

    /** A transaction of the fake transport. */
    private Callable<String> tx(String name, long latencyMillis) {
        return () -> {
            sent.add(name);
            Thread.sleep(latencyMillis);
            return name;
        };
    }

    private static long millisSince(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    // ---- order ------------------------------------------------------------------------------

    @Test
    void aLaneIsFirstInFirstOut() {
        var scheduler = scheduler(GENEROUS);
        scheduler.submit(DriveLane.STATUS, "slow", tx("slow", SLOW));
        sleep(SLOW / 3);

        List<CompletableFuture<String>> reads = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            reads.add(scheduler.submit(DriveLane.STATUS, "read" + i, tx("read" + i, 1)));
        }
        reads.forEach(CompletableFuture::join);

        assertThat(sent).containsExactly("slow", "read0", "read1", "read2", "read3", "read4");
    }

    @Test
    void anEarlierLaneGoesFirst() {
        var scheduler = scheduler(GENEROUS);
        scheduler.submit(DriveLane.STATUS, "slow", tx("slow", SLOW));
        sleep(SLOW / 3);

        var status = scheduler.submit(DriveLane.STATUS, "status", tx("status", 1));
        var config = scheduler.submit(DriveLane.CONFIG, "config", tx("config", 1));
        var setpoint = scheduler.submit(DriveLane.SETPOINT, "setpoint", tx("setpoint", 1));
        var control = scheduler.submit(DriveLane.CONTROL, "control", tx("control", 1));
        CompletableFuture.allOf(status, config, setpoint, control).join();

        assertThat(sent).containsExactly("slow", "control", "setpoint", "status", "config");
    }

    @Test
    void aStopOvertakesEverythingQueuedAndWaitsOnlyForTheTransactionInFlight() {
        var scheduler = scheduler(GENEROUS);
        scheduler.submit(DriveLane.STATUS, "inFlight", tx("inFlight", SLOW));
        sleep(SLOW / 3);
        for (int i = 0; i < 6; i++) {
            scheduler.submit(DriveLane.STATUS, "read" + i, tx("read" + i, SLOW));
        }

        long started = System.nanoTime();
        scheduler.call(DriveLane.STOP, "stop", tx("stop", SLOW));

        assertThat(millisSince(started)).isLessThanOrEqualTo(2 * SLOW + SLACK);
        assertThat(sent).startsWith("inFlight", "stop");
    }

    // ---- deadlines --------------------------------------------------------------------------

    @Test
    void aRequestStillQueuedAtItsDeadlineIsNeverSent() {
        var scheduler = scheduler(LaneDeadlines.of(Duration.ofSeconds(2), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofMillis(100)));
        scheduler.submit(DriveLane.CONFIG, "slowConfig", tx("slowConfig", 3 * SLOW));
        sleep(SLOW / 3);

        long started = System.nanoTime();
        assertThatThrownBy(() -> scheduler.call(DriveLane.STATUS, "read", tx("read", 1)))
                .isInstanceOf(DriveDeadlineException.class)
                .hasMessageContaining("never sent")
                .satisfies(e -> assertThat(((DriveDeadlineException) e).lane()).isEqualTo(DriveLane.STATUS));
        assertThat(millisSince(started)).isLessThan(3 * SLOW);

        sleep(3 * SLOW);
        assertThat(sent).containsExactly("slowConfig");
    }

    /**
     * A stop is idempotent and stopping is the safe direction, so one still queued at its deadline
     * is sent late rather than dropped; its caller already has the deadline failure.
     */
    @Test
    void aStopStillQueuedAtItsDeadlineFailsItsCallerButStillGoesOut() {
        var scheduler = scheduler(new LaneDeadlines(Duration.ofMillis(100), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)));
        var wedge = scheduler.submit(DriveLane.STATUS, "wedge", tx("wedge", 3 * SLOW));
        sleep(SLOW / 3);

        long started = System.nanoTime();
        assertThatThrownBy(() -> scheduler.call(DriveLane.STOP, "stop", tx("stop", 1)))
                .isInstanceOf(DriveDeadlineException.class)
                .hasMessageContaining("a stop still goes out")
                .satisfies(e -> assertThat(((DriveDeadlineException) e).lane()).isEqualTo(DriveLane.STOP));
        assertThat(millisSince(started)).isLessThan(3 * SLOW);
        assertThat(sent).as("nothing overtakes the transaction in flight").containsExactly("wedge");

        wedge.join();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!sent.contains("stop") && System.nanoTime() < deadline) {
            sleep(10);
        }
        assertThat(sent).as("the stop went out once the wedge ended").containsExactly("wedge", "stop");
    }

    @Test
    void aTransactionThatOutlastsItsDeadlineFailsTheCallerWhileTheIoThreadFinishesIt() {
        var scheduler = scheduler(LaneDeadlines.of(Duration.ofSeconds(2), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofMillis(100)));
        var finished = new CountDownLatch(1);

        long started = System.nanoTime();
        assertThatThrownBy(() -> scheduler.call(DriveLane.STATUS, "wedged", () -> {
            Thread.sleep(3 * SLOW);
            finished.countDown();
            return 0;
        })).isInstanceOf(DriveDeadlineException.class).hasMessageContaining("still in flight");
        assertThat(millisSince(started)).isLessThan(3 * SLOW);

        assertThat(await(finished)).as("the I/O thread finished the transaction").isTrue();
    }

    // ---- stop epoch -------------------------------------------------------------------------

    @Test
    void everyStopSubmissionBumpsTheEpochByOne() {
        var scheduler = scheduler(GENEROUS);
        assertThat(scheduler.stopEpoch()).isZero();

        scheduler.call(DriveLane.STOP, "stop", tx("stop", 1));
        scheduler.call(DriveLane.STATUS, "read", tx("read", 1));
        scheduler.call(DriveLane.CONTROL, "start", tx("start", 1));
        assertThat(scheduler.stopEpoch()).isEqualTo(1);

        CompletableFuture.allOf(scheduler.submit(DriveLane.STOP, "a", tx("a", 1)),
                scheduler.submit(DriveLane.STOP, "b", tx("b", 1))).join();
        assertThat(scheduler.stopEpoch()).isEqualTo(3);
    }

    @Test
    void aStopFailsQueuedControlAndSetpointWorkButNotReads() {
        var scheduler = scheduler(GENEROUS);
        scheduler.submit(DriveLane.STATUS, "inFlight", tx("inFlight", SLOW));
        sleep(SLOW / 3);
        var start = scheduler.submit(DriveLane.CONTROL, "start", tx("start", 1));
        var speed = scheduler.submit(DriveLane.SETPOINT, "speed", tx("speed", 1));
        var read = scheduler.submit(DriveLane.STATUS, "read", tx("read", 1));
        var config = scheduler.submit(DriveLane.CONFIG, "config", tx("config", 1));

        scheduler.call(DriveLane.STOP, "stop", tx("stop", 1));

        assertStale(start);
        assertStale(speed);
        assertThat(read.join()).isEqualTo("read");
        assertThat(config.join()).isEqualTo("config");
        assertThat(sent).containsExactly("inFlight", "stop", "read", "config");
    }

    @Test
    void workSubmittedAfterAStopRuns() {
        var scheduler = scheduler(GENEROUS);
        scheduler.call(DriveLane.STOP, "stop", tx("stop", 1));

        assertThat(scheduler.call(DriveLane.CONTROL, "start", tx("start", 1))).isEqualTo("start");
    }

    /**
     * The request is stamped with the epoch the stop just bumped, so the epoch cannot keep it behind
     * the stop: only the bump and the enqueue being one step can. The hook returns once the other
     * submitter is held up by that step, or once the idle I/O thread has sent the request ahead.
     */
    @Test
    void aControlRequestSubmittedBetweenAStopsEpochBumpAndItsEnqueueGoesOutAfterTheStop() {
        var scheduler = scheduler(GENEROUS);
        var start = new AtomicReference<CompletableFuture<String>>();
        var submitter = new AtomicReference<Thread>();
        scheduler.afterStopEpochBump(() -> {
            submitter.set(Thread.ofPlatform().start(
                    () -> start.set(scheduler.submit(DriveLane.CONTROL, "start", tx("start", 1)))));
            awaitBlockedOrSent(submitter.get(), "start");
        });

        assertThat(scheduler.call(DriveLane.STOP, "stop", tx("stop", 1))).isEqualTo("stop");
        join(submitter.get());

        try {
            assertThat(start.get().join()).isEqualTo("start");
            assertThat(sent).containsExactly("stop", "start");
        } catch (CompletionException e) {
            assertThat(e).hasCauseInstanceOf(StaleStopEpochException.class);
            assertThat(sent).containsExactly("stop");
        }
        assertThat(scheduler.stopEpoch()).isEqualTo(1);
    }

    /**
     * The loop side of the same step: a stop and a request stamped with its epoch are submitted while
     * the I/O thread, having found no stop queued, is about to pick lane work. Taking the stop and
     * picking the lanes in one locked step holds the submitter until the pick is done, so the stop
     * is seen first on the next step; with two steps the request would be picked ahead of the stop
     * (BL-234). The hook returns once the submitter is held up, or once it has queued both. It is
     * armed only after this thread's last submission, so nothing but the lock can hold the submitter.
     */
    @Test
    void aStopSubmittedWhileTheIoThreadChoosesItsNextTransactionGoesOutBeforeWorkStampedWithItsEpoch() {
        var scheduler = scheduler(GENEROUS);
        var armed = new AtomicBoolean();
        var submitted = new AtomicBoolean();
        var stop = new AtomicReference<CompletableFuture<String>>();
        var start = new AtomicReference<CompletableFuture<String>>();
        var submitter = new AtomicReference<Thread>();
        scheduler.afterStopPollLocked(() -> {
            if (!armed.getAndSet(false)) {
                return;
            }
            submitter.set(Thread.ofPlatform().start(() -> {
                stop.set(scheduler.submit(DriveLane.STOP, "stop", tx("stop", 1)));
                start.set(scheduler.submit(DriveLane.CONTROL, "start", tx("start", 1)));
                submitted.set(true);
            }));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (submitter.get().getState() != Thread.State.BLOCKED && !submitted.get()
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
        });

        var wake = scheduler.submit(DriveLane.STATUS, "wake", tx("wake", 20));
        armed.set(true);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (submitter.get() == null && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        join(submitter.get());

        assertThat(wake.join()).isEqualTo("wake");
        assertThat(stop.get().join()).isEqualTo("stop");
        try {
            assertThat(start.get().join()).isEqualTo("start");
            assertThat(sent).containsSubsequence("stop", "start");
        } catch (CompletionException e) {
            assertThat(e).hasCauseInstanceOf(StaleStopEpochException.class);
            assertThat(sent).doesNotContain("start");
        }
        assertThat(scheduler.stopEpoch()).isEqualTo(1);
    }

    /**
     * A stop's deadline starts once it is queued: a submitter held up before that is never told
     * "not sent yet" for a stop the idle I/O thread then sends at once.
     */
    @Test
    void aStopsDeadlineStartsWhenItIsQueued() {
        var scheduler = scheduler(new LaneDeadlines(Duration.ofMillis(SLOW), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)));
        scheduler.afterStopEpochBump(() -> sleep(2 * SLOW));

        var stop = scheduler.submit(DriveLane.STOP, "stop", tx("stop", 1));

        assertThat(stop.join()).isEqualTo("stop");
        assertThat(sent).containsExactly("stop");
    }

    @Test
    void aStopRefusedByCloseLeavesTheEpochUnmoved() {
        var scheduler = scheduler(GENEROUS);
        scheduler.call(DriveLane.STOP, "stop", tx("stop", 1));
        scheduler.close();

        assertThatThrownBy(() -> scheduler.submit(DriveLane.STOP, "late", tx("late", 1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("is closed");
        assertThatThrownBy(() -> scheduler.call(DriveLane.STOP, "lateSync", tx("lateSync", 1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("is closed");
        assertThat(scheduler.stopEpoch()).as("one per stop that was queued").isEqualTo(1);
        assertThat(sent).containsExactly("stop");
    }

    /**
     * close() arrives while a stop is between its epoch bump and its enqueue: it waits for that
     * step, so the stop is queued before the handle closes and goes out before the port closes.
     */
    @Test
    void aCloseThatRacesAStopSubmissionQueuesTheStopFirstAndSendsIt() {
        var lastActAfter = new CopyOnWriteArrayList<List<String>>();
        var scheduler = scheduler(GENEROUS, () -> lastActAfter.add(List.copyOf(sent)));
        var closer = new AtomicReference<Thread>();
        var closeFailure = new AtomicReference<Throwable>();
        scheduler.afterStopEpochBump(() -> {
            closer.set(Thread.ofPlatform().start(() -> {
                try {
                    scheduler.close();
                } catch (Throwable t) {
                    closeFailure.set(t);
                }
            }));
            awaitBlocked(closer.get());
        });

        var stop = scheduler.submit(DriveLane.STOP, "stop", tx("stop", 1));

        assertThat(stop.join()).isEqualTo("stop");
        join(closer.get());
        assertThat(closeFailure.get()).as("close() returned normally").isNull();
        assertThat(sent).containsExactly("stop");
        assertThat(lastActAfter).as("the port closed after the stop went out").containsExactly(List.of("stop"));
        assertThat(scheduler.stopEpoch()).isEqualTo(1);
    }

    // ---- linked groups ----------------------------------------------------------------------

    @Test
    void aGroupWithAStaleEpochRunsNothing() {
        var scheduler = scheduler(GENEROUS);
        long epoch = scheduler.stopEpoch();
        scheduler.call(DriveLane.STOP, "stop", tx("stop", 1));

        assertThatThrownBy(() -> scheduler.openGroup(epoch)).isInstanceOf(StaleStopEpochException.class);
        assertThat(sent).containsExactly("stop");
    }

    @Test
    void aStopQueuedBeforeAdmissionRejectsTheGroup() {
        var scheduler = scheduler(GENEROUS);
        scheduler.submit(DriveLane.STATUS, "inFlight", tx("inFlight", SLOW));
        sleep(SLOW / 3);
        long epoch = scheduler.stopEpoch();
        var admitted = new AtomicReference<Throwable>();
        Thread opener = Thread.ofPlatform().start(() -> {
            try {
                scheduler.openGroup(epoch).close();
            } catch (Throwable t) {
                admitted.set(t);
            }
        });
        sleep(SLOW / 5);

        scheduler.call(DriveLane.STOP, "stop", tx("stop", 1));
        join(opener);

        assertThat(admitted.get()).isInstanceOf(StaleStopEpochException.class);
    }

    /**
     * The window between the I/O thread's epoch check of an admission, outside the lock, and the
     * admission itself: a stop queued there must refuse the group, never hand the opener a group
     * that is stale before it runs (BL-236).
     */
    @Test
    void aStopQueuedBetweenTheStalenessCheckAndAdmissionRejectsTheGroup() {
        var scheduler = scheduler(GENEROUS);
        var stop = new AtomicReference<CompletableFuture<String>>();
        scheduler.beforeAdmit(() -> join(Thread.ofPlatform().start(
                () -> stop.set(scheduler.submit(DriveLane.STOP, "stop", tx("stop", 1))))));
        long epoch = scheduler.stopEpoch();

        assertThatThrownBy(() -> scheduler.openGroup(epoch)).isInstanceOf(StaleStopEpochException.class)
                .hasMessageContaining("a stop intervened");

        assertThat(stop.get().join()).isEqualTo("stop");
        assertThat(sent).containsExactly("stop");
        assertThat(scheduler.stopEpoch()).isEqualTo(1);
        assertThat(scheduler.call(DriveLane.CONTROL, "start", tx("start", 1))).isEqualTo("start");
        assertThat(scheduler.isInsideOwnGroup()).isFalse();
    }

    @Test
    void nothingButAStopRunsBetweenAGroupsCalls() {
        var scheduler = scheduler(GENEROUS);
        CompletableFuture<String> outside;

        try (var group = scheduler.openGroup(scheduler.stopEpoch())) {
            scheduler.callLinked(group, DriveLane.SETPOINT, "g1", tx("g1", 20));
            outside = fromAnotherThread(() -> scheduler.submit(DriveLane.STATUS, "outside", tx("outside", 1)));
            sleep(SLOW);
            scheduler.callLinked(group, DriveLane.CONTROL, "g2", tx("g2", 20));
        }
        outside.join();

        assertThat(sent).containsExactly("g1", "g2", "outside");
    }

    @Test
    void aStopDuringAGroupRunsBetweenItsCallsAndCutsItShort() {
        var scheduler = scheduler(GENEROUS);
        CompletableFuture<String> outside;

        try (var group = scheduler.openGroup(scheduler.stopEpoch())) {
            scheduler.callLinked(group, DriveLane.SETPOINT, "g1", tx("g1", 20));
            outside = fromAnotherThread(() -> scheduler.submit(DriveLane.STATUS, "outside", tx("outside", 1)));
            Thread stopper = Thread.ofPlatform().start(() -> scheduler.call(DriveLane.STOP, "stop", tx("stop", 1)));
            join(stopper);

            assertThatThrownBy(() -> scheduler.callLinked(group, DriveLane.CONTROL, "g2", tx("g2", 1)))
                    .isInstanceOf(StaleStopEpochException.class);
            // The cut freed the lanes: the read goes out while the body still holds the group open.
            assertThat(outside).succeedsWithin(Duration.ofMillis(SLOW + SLACK)).isEqualTo("outside");
        }

        assertThat(sent).containsExactly("g1", "stop", "outside");
    }

    /**
     * A group that reads the epoch a stop just bumped, before that stop is queued, is fenced on the
     * new epoch, so it must run after the stop, not ahead of it.
     */
    @Test
    void aGroupThatReadsTheEpochOfAStopNotYetQueuedRunsAfterTheStop() {
        var scheduler = scheduler(GENEROUS);
        var opener = new AtomicReference<Thread>();
        var g1 = new AtomicReference<Object>();
        scheduler.afterStopEpochBump(() -> {
            opener.set(Thread.ofPlatform().start(() -> {
                try (var group = scheduler.openGroup(scheduler.stopEpoch())) {
                    g1.set(scheduler.callLinked(group, DriveLane.SETPOINT, "g1", tx("g1", 1)));
                } catch (Throwable t) {
                    g1.set(t);
                }
            }));
            awaitBlockedOrSent(opener.get(), "g1");
        });

        assertThat(scheduler.call(DriveLane.STOP, "stop", tx("stop", 1))).isEqualTo("stop");
        join(opener.get());

        assertThat(g1.get()).isEqualTo("g1");
        assertThat(sent).containsExactly("stop", "g1");
        assertThat(scheduler.stopEpoch()).isEqualTo(1);
    }

    /** A stop dispatches ahead of the group anyway, so refusing one protects nothing. */
    @Test
    void aStopFromTheGroupsOwnThreadGoesOutAndCutsTheGroupShort() {
        var scheduler = scheduler(GENEROUS);

        try (var group = scheduler.openGroup(scheduler.stopEpoch())) {
            scheduler.callLinked(group, DriveLane.SETPOINT, "g1", tx("g1", 1));
            assertThat(scheduler.call(DriveLane.STOP, "stop", tx("stop", 1))).isEqualTo("stop");
            assertThat(scheduler.submit(DriveLane.STOP, "asyncStop", tx("asyncStop", 1)).join())
                    .isEqualTo("asyncStop");

            assertThatThrownBy(() -> scheduler.callLinked(group, DriveLane.CONTROL, "g2", tx("g2", 1)))
                    .isInstanceOf(StaleStopEpochException.class);
        }

        assertThat(sent).containsExactly("g1", "stop", "asyncStop");
    }

    @Test
    void theOwnerOfAGroupCannotBypassIt() {
        var scheduler = scheduler(GENEROUS);

        try (var group = scheduler.openGroup(scheduler.stopEpoch())) {
            assertThatThrownBy(() -> scheduler.call(DriveLane.STATUS, "outside", tx("outside", 1)))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> scheduler.openGroup(group.expectedEpoch()))
                    .isInstanceOf(IllegalStateException.class);
        }
        assertThat(sent).isEmpty();
    }

    @Test
    void aGroupThatSubmitsNothingForTheControlDeadlineIsAbandoned() {
        var scheduler = scheduler(LaneDeadlines.of(Duration.ofMillis(SLOW), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofSeconds(2)));
        var group = scheduler.openGroup(scheduler.stopEpoch());
        var outside = Thread.ofPlatform().start(() -> scheduler.call(DriveLane.STATUS, "outside", tx("outside", 1)));

        join(outside);
        assertThat(sent).containsExactly("outside");
        assertThatThrownBy(() -> scheduler.callLinked(group, DriveLane.CONTROL, "late", tx("late", 1)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("abandoned");
        group.close();
    }

    // ---- completions and the I/O thread ------------------------------------------------------

    @Test
    void completionsNeverRunOnTheIoThread() {
        var scheduler = scheduler(GENEROUS);
        var seenIn = new AtomicReference<String>();
        var seenOut = new AtomicReference<String>();

        scheduler.submit(DriveLane.STATUS, "read", () -> {
            seenIn.set(Thread.currentThread().getName());
            Thread.sleep(SLOW);
            return 1;
        }).thenApply(v -> {
            seenOut.set(Thread.currentThread().getName());
            return v;
        }).join();

        assertThat(seenIn.get()).isEqualTo("test-io");
        assertThat(seenOut.get()).isNotEqualTo("test-io");
    }

    @Test
    void aSyncCallFromTheIoThreadIsRefusedWithoutDeadlock() {
        var scheduler = scheduler(GENEROUS);

        assertThatThrownBy(() -> scheduler.call(DriveLane.STATUS, "callsBack",
                () -> scheduler.call(DriveLane.STATUS, "inner", tx("inner", 1))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("own I/O thread");
        assertThat(sent).isEmpty();
    }

    @Test
    void aSyncCallIgnoresAnInterruptAndKeepsIt() {
        var scheduler = scheduler(GENEROUS);

        Thread.currentThread().interrupt();
        try {
            assertThat(scheduler.call(DriveLane.STOP, "stop", tx("stop", 20))).isEqualTo("stop");
            assertThat(Thread.currentThread().isInterrupted()).as("interrupt kept").isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aFailureKeepsItsOwnType() {
        var scheduler = scheduler(GENEROUS);

        assertThatThrownBy(() -> scheduler.call(DriveLane.SETPOINT, "refused", () -> {
            throw new IllegalArgumentException("ramp too long");
        })).isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("ramp too long");
        var future = scheduler.submit(DriveLane.SETPOINT, "refused", () -> {
            throw new IllegalArgumentException("ramp too long");
        });
        assertThatThrownBy(future::join).isInstanceOf(CompletionException.class)
                .hasCauseExactlyInstanceOf(IllegalArgumentException.class);
    }

    // ---- close ------------------------------------------------------------------------------

    @Test
    void closeWaitsForTheTransactionInFlightSendsQueuedStopsAndFailsTheRest() {
        var scheduler = scheduler(GENEROUS);
        var inFlight = scheduler.submit(DriveLane.STATUS, "inFlight", tx("inFlight", SLOW));
        sleep(SLOW / 3);
        var queued = scheduler.submit(DriveLane.STATUS, "queued", tx("queued", 1));
        var queuedStop = scheduler.submit(DriveLane.STOP, "queuedStop", tx("queuedStop", 1));

        long started = System.nanoTime();
        scheduler.close();

        assertThat(scheduler.isTerminated()).as("nothing in flight once close returns").isTrue();
        assertThat(millisSince(started)).isLessThanOrEqualTo(SLOW + SLACK);
        assertThat(inFlight.join()).isEqualTo("inFlight");
        assertThat(sent).as("a stop queued at close still goes out").containsExactly("inFlight", "queuedStop");
        assertThat(queuedStop.join()).isEqualTo("queuedStop");
        assertThatThrownBy(queued::join).hasCauseInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> scheduler.submit(DriveLane.STOP, "late", tx("late", 1)))
                .isInstanceOf(IllegalStateException.class);

        long again = System.nanoTime();
        scheduler.close();
        assertThat(millisSince(again)).as("idempotent").isLessThan(SLOW);
    }

    /**
     * A wedged transfer cannot be aborted, so close() gives up at the STOP deadline and says so
     * rather than return with it in flight: a caller that opened a fresh handle then would put a
     * second session on the drive. The I/O thread finishes the close by itself: the stop whose
     * caller already got the deadline failure goes out, then the last act closes the port.
     */
    @Test
    void closeThrowsPendingAtTheStopDeadlineWhileATransferIsWedgedAndTheIoThreadFinishesTheClose() {
        var lastActThreads = new CopyOnWriteArrayList<String>();
        var scheduler = scheduler(new LaneDeadlines(Duration.ofMillis(SLOW), Duration.ofMillis(SLOW),
                Duration.ofMillis(SLOW), Duration.ofMillis(SLOW), Duration.ofMillis(SLOW)),
                () -> lastActThreads.add(Thread.currentThread().getName()));
        var wedge = scheduler.submit(DriveLane.STATUS, "wedged", tx("wedged", 8 * SLOW));
        sleep(SLOW / 3);
        assertThatThrownBy(() -> scheduler.call(DriveLane.STOP, "stop", tx("stop", 1)))
                .isInstanceOf(DriveDeadlineException.class);
        assertThat(sent).as("the stop is still queued behind the wedge").containsExactly("wedged");

        long started = System.nanoTime();
        assertThatThrownBy(scheduler::close).isInstanceOf(DriveClosePendingException.class)
                .hasMessageContaining("still open");
        assertThat(millisSince(started)).as("bounded by the STOP deadline").isLessThanOrEqualTo(SLOW + SLACK);
        assertThat(scheduler.isTerminated()).as("the wedge is still in flight").isFalse();
        assertThat(lastActThreads).as("the port is still open").isEmpty();
        assertThatThrownBy(() -> scheduler.submit(DriveLane.STOP, "late", tx("late", 1)))
                .as("closed to callers all the same").isInstanceOf(IllegalStateException.class);

        awaitTerminated(scheduler);
        assertThat(sent).containsExactly("wedged", "stop");
        assertThat(lastActThreads).as("the port closed once, on the I/O thread").containsExactly("test-io");
        assertThatThrownBy(wedge::join).as("its caller had the deadline failure")
                .hasCauseInstanceOf(DriveDeadlineException.class);

        long again = System.nanoTime();
        scheduler.close();
        assertThat(millisSince(again)).as("a later close returns at once").isLessThan(SLOW);
        assertThat(lastActThreads).hasSize(1);
    }

    @Test
    void closeOnAnIdleSchedulerRunsTheLastActOnTheIoThreadBeforeReturning() {
        var lastActThreads = new CopyOnWriteArrayList<String>();
        var scheduler = scheduler(GENEROUS, () -> lastActThreads.add(Thread.currentThread().getName()));

        scheduler.close();

        assertThat(scheduler.isTerminated()).isTrue();
        assertThat(lastActThreads).containsExactly("test-io");
        scheduler.close();
        assertThat(lastActThreads).as("once").hasSize(1);
    }

    /**
     * The port close runs on the I/O thread, so its failure is handed to a closer: the first one to
     * see the I/O thread ended - here the second, since the first gave up at the STOP deadline.
     */
    @Test
    void aLastActFailureIsRethrownToTheFirstCloserThatSeesTheIoThreadEnded() {
        var scheduler = scheduler(new LaneDeadlines(Duration.ofMillis(SLOW), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2)), () -> {
            throw new IllegalStateException("port close failed");
        });
        scheduler.submit(DriveLane.STATUS, "wedged", tx("wedged", 3 * SLOW));
        sleep(SLOW / 3);

        assertThatThrownBy(scheduler::close).isInstanceOf(DriveClosePendingException.class);
        awaitTerminated(scheduler);
        assertThatThrownBy(scheduler::close).isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("port close failed");
        assertThatCode(scheduler::close).as("reported once").doesNotThrowAnyException();
    }

    @Test
    void aCheckedLastActFailureReachesTheCloserAsADriveCommunicationException() {
        var scheduler = scheduler(GENEROUS, () -> sneakyThrow(new Exception("negative confirmation")));

        assertThatThrownBy(scheduler::close).isExactlyInstanceOf(DriveCommunicationException.class)
                .hasRootCauseMessage("negative confirmation");
    }

    @Test
    void closeOnTheIoThreadIsRefused() {
        var scheduler = scheduler(GENEROUS);

        assertThatThrownBy(() -> scheduler.call(DriveLane.STATUS, "closesItself", () -> {
            scheduler.close();
            return 0;
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("own I/O thread");
        assertThat(scheduler.isTerminated()).isFalse();
    }

    @Test
    void anErrorInOneTransactionFailsOnlyItsFuture() {
        var scheduler = scheduler(GENEROUS);

        var broken = scheduler.submit(DriveLane.STATUS, "broken", () -> {
            throw new AssertionError("native fault");
        });

        assertThatThrownBy(broken::join).hasCauseInstanceOf(AssertionError.class);
        assertThat(scheduler.call(DriveLane.STATUS, "next", tx("next", 1))).isEqualTo("next");
    }

    @Test
    void anErrorInOneTransactionDoesNotStopAQueuedStop() {
        var scheduler = scheduler(GENEROUS);
        var broken = scheduler.submit(DriveLane.STATUS, "broken", () -> {
            sent.add("broken");
            Thread.sleep(SLOW);
            throw new AssertionError("native fault");
        });
        sleep(SLOW / 3);

        assertThat(scheduler.call(DriveLane.STOP, "stop", tx("stop", 1))).isEqualTo("stop");
        assertThatThrownBy(broken::join).hasCauseInstanceOf(AssertionError.class);
        assertThat(sent).containsExactly("broken", "stop");
    }

    /**
     * An Error raised on the I/O thread outside a transaction's own failure handling ends it. The
     * stop it had in hand, the one still queued and the queued read cannot go out any more; their
     * callers are told so - not that the handle was closed or a deadline passed - and the port
     * still closes. A stop submitted afterwards is refused and moves no epoch.
     */
    @Test
    void anErrorEscapingDispatchFailsTheStopsAsStoppedDispatchingAndStillRunsTheLastAct() {
        var lastActThreads = new CopyOnWriteArrayList<String>();
        var scheduler = scheduler(GENEROUS, () -> lastActThreads.add(Thread.currentThread().getName()));
        var armed = new AtomicBoolean();
        var escaped = new AssertionError("escaped the transaction");
        scheduler.beforeDispatch(() -> {
            if (armed.getAndSet(false)) {
                throw escaped;
            }
        });
        scheduler.submit(DriveLane.STATUS, "wedge", tx("wedge", SLOW));
        sleep(SLOW / 3);
        armed.set(true);
        var read = scheduler.submit(DriveLane.STATUS, "read", tx("read", 1));
        var inHand = scheduler.submit(DriveLane.STOP, "inHand", tx("inHand", 1));
        var queued = scheduler.submit(DriveLane.STOP, "queued", tx("queued", 1));

        for (var future : List.of(inHand, queued, read)) {
            assertThatThrownBy(future::join).hasCauseInstanceOf(IllegalStateException.class)
                    .cause().hasMessageContaining("stopped dispatching")
                    .hasMessageNotContaining("was closed").hasMessageNotContaining("deadline")
                    .cause().as("the Error rides on the failure it caused").isSameAs(escaped);
        }
        awaitTerminated(scheduler);
        assertThat(sent).containsExactly("wedge");
        assertThat(lastActThreads).as("the port closed on the I/O thread").containsExactly("test-io");
        assertThatThrownBy(() -> scheduler.submit(DriveLane.STOP, "late", tx("late", 1)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(scheduler.stopEpoch()).isEqualTo(2);
        assertThatCode(scheduler::close).doesNotThrowAnyException();
    }

    /**
     * close() reports only the last act's failure: an Error that ended the I/O thread is not a close
     * failure - the port closed - so close() returns normally and tier 2 may open the next session.
     * The Error went to the thread's uncaught handler and rode on the failures it caused (BL-235).
     */
    @Test
    void anErrorThatEndedTheIoThreadNeverReachesClose() {
        var lastActRuns = new CopyOnWriteArrayList<String>();
        var scheduler = scheduler(GENEROUS, () -> lastActRuns.add("port closed"));
        scheduler.beforeDispatch(() -> {
            throw new AssertionError("escaped the transaction");
        });
        var read = scheduler.submit(DriveLane.STATUS, "read", tx("read", 1));
        assertThatThrownBy(read::join).hasCauseInstanceOf(IllegalStateException.class)
                .cause().hasCauseInstanceOf(AssertionError.class);
        awaitTerminated(scheduler);

        assertThatCode(scheduler::close).doesNotThrowAnyException();
        assertThat(lastActRuns).containsExactly("port closed");
        assertThat(sent).isEmpty();
    }

    // ---- helpers ----------------------------------------------------------------------------

    /** Returns once {@code thread} waits for a monitor - here the scheduler's lock, held by the caller. */
    private static void awaitBlocked(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(thread.getState()).as(thread.getName() + " blocked on the lock").isEqualTo(Thread.State.BLOCKED);
    }

    /** {@link #awaitBlocked}, or until the transaction {@code name} went out instead. */
    private void awaitBlockedOrSent(Thread thread, String name) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.BLOCKED && !sent.contains(name)
                && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    private static void assertStale(CompletableFuture<?> future) {
        assertThatThrownBy(future::join).isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(StaleStopEpochException.class);
    }

    /** The group's owner may not submit outside it, so another thread does. */
    private static <T> T fromAnotherThread(Supplier<T> submit) {
        var result = new AtomicReference<T>();
        join(Thread.ofPlatform().start(() -> result.set(submit.get())));
        return result.get();
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void join(Thread thread) {
        try {
            thread.join(Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertThat(thread.isAlive()).as(thread.getName() + " finished").isFalse();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
