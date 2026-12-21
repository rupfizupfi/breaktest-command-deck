package ch.rupfizupfi.deck.testrunner;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class StatusPersistSchedulerTest {

    @Test
    void aRetryRunsOnTheWriteThreadAfterItsDelay() throws InterruptedException {
        StatusPersistScheduler scheduler = new StatusPersistScheduler(1_000);
        try {
            CountDownLatch ran = new CountDownLatch(1);
            AtomicReference<Thread> thread = new AtomicReference<>();
            scheduler.schedule(() -> {
                thread.set(Thread.currentThread());
                ran.countDown();
            }, Duration.ofMillis(10));

            assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(thread.get().getName()).isEqualTo("test-status-persist");
            assertThat(thread.get().isDaemon()).as("a retry must never keep the JVM alive").isTrue();
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void stopLetsAQueuedHealthySaveLand() {
        StatusPersistScheduler scheduler = new StatusPersistScheduler(2_000);
        AtomicBoolean landed = new AtomicBoolean();
        scheduler.execute(() -> sleep(100));
        scheduler.execute(() -> landed.set(true));

        scheduler.stop();

        assertThat(landed).isTrue();
    }

    @Test
    void stopInterruptsAStuckSaveWithinItsBound() throws InterruptedException {
        StatusPersistScheduler scheduler = new StatusPersistScheduler(200);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        scheduler.execute(() -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        });
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        long start = System.nanoTime();
        scheduler.stop();

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(2_000);
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    /** The link may be back long before the retry's backoff ends: stop() tries it once now. */
    @Test
    void stopGivesARetryStillInBackoffOneImmediateAttemptThenRefusesNewWork() {
        StatusPersistScheduler scheduler = new StatusPersistScheduler(2_000);
        AtomicReference<Thread> landedOn = new AtomicReference<>();
        scheduler.schedule(() -> landedOn.set(Thread.currentThread()), Duration.ofHours(1));

        long start = System.nanoTime();
        scheduler.stop();

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(2_000);
        assertThat(landedOn.get()).as("the save landed").isNotNull();
        assertThat(landedOn.get().getName()).isEqualTo("test-status-persist");
        assertThatThrownBy(() -> scheduler.execute(() -> { })).isInstanceOf(RejectedExecutionException.class);
        assertThatThrownBy(() -> scheduler.schedule(() -> { }, Duration.ZERO))
                .isInstanceOf(RejectedExecutionException.class);
    }

    @Test
    void aRetryThatHangsAtStopIsCutOffWithinTheBound() throws InterruptedException {
        StatusPersistScheduler scheduler = new StatusPersistScheduler(200);
        CountDownLatch interrupted = new CountDownLatch(1);
        scheduler.schedule(() -> {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
        }, Duration.ofHours(1));

        long start = System.nanoTime();
        scheduler.stop();

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(2_000);
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void aNewerClaimOnARowSupersedesTheOlderOneAndLeavesOtherRowsAlone() {
        StatusPersistScheduler scheduler = new StatusPersistScheduler(200);
        try {
            long older = scheduler.claim(7);
            long otherRow = scheduler.claim(8);
            assertThat(scheduler.holdsClaim(7, older)).isTrue();

            long newer = scheduler.claim(7);

            assertThat(scheduler.holdsClaim(7, older)).isFalse();
            assertThat(scheduler.holdsClaim(7, newer)).isTrue();
            assertThat(scheduler.holdsClaim(8, otherRow)).isTrue();
        } finally {
            scheduler.stop();
        }
    }

    @Test
    void theMotorStopOnShutdownNeverWaitsOnTheDatabase() {
        // Lifecycle stop runs from the highest phase down.
        assertThat(new StatusPersistScheduler().getPhase())
                .isLessThan(new ShutdownSafeStop(mock(MotorSafetyController.class)).getPhase());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
