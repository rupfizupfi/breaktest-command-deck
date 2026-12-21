package ch.rupfizupfi.deck.testrunner;

import ch.rupfizupfi.deck.data.TestParameter;
import ch.rupfizupfi.deck.data.TestResult;
import ch.rupfizupfi.deck.data.TestType;
import ch.rupfizupfi.deck.device.HardwareModeInfo;
import ch.rupfizupfi.deck.filesystem.CSVStoreService;
import ch.rupfizupfi.deck.messaging.StompTopicAudience;
import ch.rupfizupfi.deck.rig.RigLimits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;


import java.io.IOException;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestRunnerThreadTest {

    /** Long enough for a run's startup on a loaded CI machine. */
    private static final long RUN_END_TIMEOUT_MS = 5000;

    private TestRunnerFactory testRunnerFactory;
    private MotorSafetyController motorSafetyController;
    private TestLogger testLogger;
    private TestRunnerThread runner;

    @BeforeEach
    void wireRunner() {
        testRunnerFactory = mock(TestRunnerFactory.class);
        motorSafetyController = mock(MotorSafetyController.class);
        testLogger = mock(TestLogger.class);

        when(testRunnerFactory.createLogger(any())).thenReturn(testLogger);
        when(motorSafetyController.safeStop(anyString())).thenReturn(
                new SafeStopResult(SafeStopResult.Tier.EXISTING_HANDLE, true, true, true, 0, "standstill"));

        // A run view is already watching, so no test waits out the live-view bound unless it means to.
        StompTopicAudience audience = new StompTopicAudience();
        LiveViewSubscriptions.subscribeToForceFeed(audience, "live-view");
        runner = runnerFor(audience);
    }

    private TestRunnerThread runnerFor(StompTopicAudience audience) {
        return new TestRunnerThread(testRunnerFactory, motorSafetyController,
                new HardwareModeInfo("simulated"), audience);
    }

    @AfterEach
    void leaveTheBootGateOpen() {
        BootDeEnergizeGate.resetForTests();
    }

    @Test
    void aStartDuringTheBootDeEnergizeIsRefusedBeforeItTouchesAnything() {
        // H-13: a run started now would be de-energized mid-setup and hang at zero force.
        BootDeEnergizeGate.begin(BootDeEnergizer.PURPOSE);
        runner.bootDeEnergizeWaitMs = 100;

        assertThatThrownBy(() -> runner.startThread(runnableDestructive()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("bench is still initialising, still pending after 100 ms: "
                        + BootDeEnergizer.PURPOSE + ". ");

        assertThat(runner.isRunning()).isFalse();
        assertThat(runner.snapshot()).isNull();
        verify(motorSafetyController, never()).clearStopLatch();
        verify(testRunnerFactory, never()).createLogger(any());
    }

    @Test
    @Timeout(15)
    void aStartWaitsOutABootDeEnergizeThatFinishesWithinTheBound() throws Exception {
        wireRunScope();
        CountDownLatch token = BootDeEnergizeGate.begin(BootDeEnergizer.PURPOSE);
        Thread.ofPlatform().start(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            BootDeEnergizeGate.complete(token);
        });

        runner.startThread(testResult(null));

        assertThat(BootDeEnergizeGate.isPending()).isFalse();
        verify(motorSafetyController).clearStopLatch();
        awaitRunEnd();
    }

    /** I15: per-run state is reset at start, and a Start is refused while the last run's stop executes. */
    @Test
    void aStartIsRefusedWhileTheLastRunsStopIsStillExecuting() {
        doThrow(new IllegalStateException("refusing to clear the motor safety stop latch, a stop is still executing"))
                .when(motorSafetyController).clearStopLatch();

        assertThatThrownBy(() -> runner.startThread(runnableDestructive()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("a stop is still executing");

        assertThat(runner.isRunning()).isFalse();
        verify(testRunnerFactory, never()).createLogger(any());
    }

    @Test
    void startRefusesTheRunWhenTheLogFileCannotBeOpened() throws IOException {
        doThrow(new IOException("result directory is read-only")).when(testLogger).begin();

        assertThatThrownBy(() -> runner.startThread(testResult(TestType.DESTRUCTIVE)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Could not start the run");

        assertThat(runner.isRunning()).isFalse();
        // No state machine and no runner thread: the run never got past its own logger.
        assertThat(runner.snapshot()).isNull();
        verify(testRunnerFactory, never()).createRunFiles(anyLong());
        verify(testRunnerFactory, never()).createStateBroadcaster(anyLong(), any());
    }

    @Test
    void aRefusedStartClosesTheRunLog() {
        wireRunScope();
        when(testRunnerFactory.createGapRecorder(anyLong(), any(), any()))
                .thenThrow(new IllegalStateException("result directory vanished"));

        assertThatThrownBy(() -> runner.startThread(testResult(TestType.DESTRUCTIVE)))
                .isInstanceOf(IllegalStateException.class);

        assertThat(runner.isRunning()).isFalse();
        // The log was already open when the start was refused, so the refusal owns closing it.
        verify(testLogger, times(1)).end();

        // Nothing is running, so an operator Stop adds no second close.
        runner.stopThread();
        verify(testLogger, times(1)).end();
    }

    @Test
    @Timeout(15)
    void anUntypedParameterFaultsTheRunNamingTheMissingType() throws Exception {
        // The one unrunnable parameter left (I21): a stored value outside the three fails the load
        // in TestTypeConverter and never reaches a runner.
        wireRunScope();

        runner.startThread(testResult(null));
        awaitRunEnd();

        ArgumentCaptor<String> lines = ArgumentCaptor.forClass(String.class);
        verify(testLogger, atLeastOnce()).log(lines.capture());
        assertThat(lines.getAllValues())
                .anyMatch(line -> line.contains("unknown test parameter type: null"));

        assertThat(runner.snapshot()).isNotNull();
        assertThat(runner.snapshot().state()).isEqualTo(TestState.FAULT);
        verify(testLogger, times(1)).end();

        // Nothing is running any more, so an operator Stop arriving late adds no second close.
        runner.stopThread();
        verify(testLogger, times(1)).end();
    }

    @Test
    @Timeout(15)
    void aStopDuringStartupAbortsTheRunAndLatchesBeforeAnythingCanEnergize() throws Exception {
        wireRunScope();
        CountDownLatch inStartup = blockRunnerInStartup();

        runner.startThread(runnableDestructive());
        assertThat(inStartup.await(5, TimeUnit.SECONDS)).isTrue();

        runner.stopThread();

        // STARTING -> STOPPING is illegal; before the fix the Stop was dropped and setup() energized.
        assertThat(runner.snapshot().state()).isEqualTo(TestState.ABORTED);
        verify(motorSafetyController).latchStop(anyString());
        awaitRunEnd();
        // The run's last stop is not provisional, so the Stop runs none of its own.
        verify(motorSafetyController, never()).safeStop(anyString());
    }

    /**
     * BL-228: the Stop's interrupt cut the runner's own stop short (its tier-2 verify), so the run's
     * last stop is provisional and nothing else of the run stops again. The Stop re-runs it from its
     * own thread, once the runner has ended.
     */
    @Test
    @Timeout(15)
    void anOperatorStopWhoseInterruptCutTheRunnersStopShortReRunsItFromTheStopThread() throws Exception {
        wireRunScope();
        CountDownLatch inStartup = blockRunnerInStartup();
        when(motorSafetyController.isLastStopRetryable()).thenReturn(true);
        AtomicBoolean runnerAliveAtRetry = new AtomicBoolean(true);
        when(motorSafetyController.safeStop(contains("cut short"))).thenAnswer(invocation -> {
            runnerAliveAtRetry.set(((Thread) getField("thread")).isAlive());
            return new SafeStopResult(SafeStopResult.Tier.FRESH_HANDLE, true, true, true, 0, "standstill");
        });

        runner.startThread(runnableDestructive());
        assertThat(inStartup.await(5, TimeUnit.SECONDS)).isTrue();
        runner.stopThread();

        verify(motorSafetyController, times(1)).safeStop(anyString());
        verify(motorSafetyController).safeStop(contains("cut short"));
        assertThat(runnerAliveAtRetry).as("re-run only after the runner ended").isFalse();
        awaitRunEnd();
    }

    @Test
    @Timeout(15)
    void aSecondResultIsRefusedWhileARunIsActiveButTheSameOneIsIdempotent() throws Exception {
        wireRunScope();
        CountDownLatch inStartup = blockRunnerInStartup();
        runner.startThread(runnableDestructive());
        assertThat(inStartup.await(5, TimeUnit.SECONDS)).isTrue();

        // A remount of the view that started it (React StrictMode does this) must not throw.
        runner.startThread(runnableDestructive());
        TestResult other = runnableDestructive();
        other.setId(8L);
        assertThatThrownBy(() -> runner.startThread(other))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("run 7 is active");
        assertThat(runner.isActiveRun(7L)).isTrue();
        assertThat(runner.isActiveRun(8L)).isFalse();

        runner.stopThread();
        awaitRunEnd();
    }

    /**
     * H-16: a run that ends before startThread returns must leave the bench free. The runner thread
     * here runs the whole run inside start(), the worst-case schedule; with running set after
     * start() the run's own end cleared it first and every later Start was refused.
     */
    @Test
    @Timeout(15)
    void aRunThatEndsBeforeStartReturnsLeavesTheBenchFreeForTheNextStart() {
        wireRunScope();
        StompTopicAudience audience = new StompTopicAudience();
        LiveViewSubscriptions.subscribeToForceFeed(audience, "live-view");
        runner = new TestRunnerThread(testRunnerFactory, motorSafetyController,
                new HardwareModeInfo("simulated"), audience) {
            @Override
            Thread newRunnerThread(Runnable body) {
                return new Thread(body, "TestRunnerThread") {
                    @Override
                    public synchronized void start() {
                        run();
                    }
                };
            }
        };

        // Untyped, so the run faults in STARTING and has fully ended when start() returns.
        runner.startThread(testResult(null));

        assertThat(runner.snapshot().state()).isEqualTo(TestState.FAULT);
        assertThat(runner.isRunning()).isFalse();

        TestResult next = testResult(null);
        next.setId(8L);
        runner.startThread(next);
        assertThat(runner.isRunning()).isFalse();
        verify(testLogger, times(2)).end();
    }

    /**
     * OQ-23: the run view subscribes while its Start is already on the way. The run holds before
     * anything of the run is built - program, devices, the measurement that produces the first force
     * batch - until the subscription lands, so a view 500 ms late still gets batch 1.
     */
    @Test
    @Timeout(15)
    void aStartWaitsForALateLiveViewBeforeAnythingIsMeasured() throws Exception {
        wireRunScope();
        StompTopicAudience audience = new StompTopicAudience();
        runner = runnerFor(audience);
        runner.liveViewWaitMs = 5000;
        AtomicLong programAt = recordProgramCreation();

        long startedAt = System.nanoTime();
        runner.startThread(runnableDestructive());
        Thread.sleep(500);
        verify(testRunnerFactory, never()).createProgram(any(), any());
        verify(testRunnerFactory, never()).deviceService();
        long subscribedAt = System.nanoTime();
        LiveViewSubscriptions.subscribeToForceFeed(audience, "late-view");
        awaitRunEnd();

        assertThat(programAt.get()).as("the program is built after the subscription").isGreaterThan(subscribedAt);
        assertThat(TimeUnit.NANOSECONDS.toMillis(programAt.get() - startedAt)).isGreaterThanOrEqualTo(500);
        assertThat(TimeUnit.NANOSECONDS.toMillis(programAt.get() - subscribedAt))
                .as("released by the subscription, not by the bound").isLessThan(1000);
        verify(testLogger, never()).log(contains("no live view subscribed"));
    }

    /** Nobody subscribes (an API start, a closed tab): the run still starts once the bound runs out. */
    @Test
    @Timeout(15)
    void aStartWithNoLiveViewProceedsOnceTheBoundRunsOut() throws Exception {
        wireRunScope();
        runner = runnerFor(new StompTopicAudience());
        runner.liveViewWaitMs = 300;
        AtomicLong programAt = recordProgramCreation();

        long startedAt = System.nanoTime();
        runner.startThread(runnableDestructive());
        long startReturnedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        awaitRunEnd();

        assertThat(startReturnedMs).as("the request thread never waits").isLessThan(300);
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(programAt.get() - startedAt);
        assertThat(waitedMs).isBetween(300L, 2000L);
        verify(testLogger).log("no live view subscribed to the force feed within 300 ms, starting anyway");
    }

    /** A Stop pressed while the start waits for a live view ends the run at once, not after the bound. */
    @Test
    @Timeout(15)
    void aStopDuringTheLiveViewWaitAbortsTheRunWithoutWaitingOutTheBound() throws Exception {
        wireRunScope();
        runner = runnerFor(new StompTopicAudience());
        runner.liveViewWaitMs = 10_000;

        runner.startThread(runnableDestructive());
        Thread runnerThread = (Thread) getField("thread");
        await(() -> runnerThread.getState() == Thread.State.TIMED_WAITING);
        long stoppedAt = System.nanoTime();
        runner.stopThread();
        awaitRunEnd();

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stoppedAt)).isLessThan(5000);
        assertThat(runner.snapshot().state()).isEqualTo(TestState.ABORTED);
        verify(testRunnerFactory, never()).createProgram(any(), any());
    }

    /** Stamps when the runner builds its program, then fails the start so the run ends there. */
    private AtomicLong recordProgramCreation() {
        AtomicLong at = new AtomicLong();
        when(testRunnerFactory.createProgram(any(), any())).thenAnswer(invocation -> {
            at.set(System.nanoTime());
            throw new IllegalStateException("the test ends the run here");
        });
        return at;
    }

    /** The request-thread answers keep their texts; the run loop only acts on what they accepted. */
    @Test
    void resumeAndAbortRefusalsKeepTheirTexts() throws Exception {
        assertThat(runner.resumeTest("operator").detail()).isEqualTo("no test run is active");
        assertThat(runner.abortTest("operator").detail()).isEqualTo("no test run is active");

        TestStateMachine machine = new TestStateMachine();
        machine.transition(TestState.STARTING, "run requested");
        machine.transition(TestState.RUNNING, "setup complete");
        setField("stateMachine", machine);
        TestRunnerThread.ResumeResponse refused = runner.resumeTest("operator");
        assertThat(refused.accepted()).isFalse();
        assertThat(refused.state()).isEqualTo(TestState.RUNNING);
        assertThat(refused.detail()).isEqualTo("resume is only possible from a safe hold, the run is in RUNNING");

        machine.transition(TestState.FAULT, "boom");
        assertThat(runner.abortTest("operator").detail()).isEqualTo("the run has already ended");
    }

    /** Parks the runner inside createProgram, i.e. in STARTING, until it is interrupted. */
    private CountDownLatch blockRunnerInStartup() {
        CountDownLatch entered = new CountDownLatch(1);
        when(testRunnerFactory.createProgram(any(), any())).thenAnswer(invocation -> {
            entered.countDown();
            new CountDownLatch(1).await();
            return null;
        });
        return entered;
    }

    private TestResult runnableDestructive() {
        TestResult result = testResult(TestType.DESTRUCTIVE);
        result.testParameter.speed = 10;
        result.testParameter.upperShutOffThreshold = 50.0;
        result.testParameter.lowerShutOffThreshold = 1.0;
        return result;
    }

    /** Everything {@code startThread} pulls from the factory for a run that reaches its runner thread. */
    private void wireRunScope() {
        when(testRunnerFactory.recoveryProperties()).thenReturn(new RecoveryProperties());
        when(testRunnerFactory.rigLimits()).thenReturn(RigLimits.DEFAULTS);
        when(testRunnerFactory.createRunFiles(anyLong()))
                .thenReturn(new CSVStoreService.TestRunFiles("force.csv", "gaps.json"));
        when(testRunnerFactory.createGapRecorder(anyLong(), any(), any())).thenReturn(mock(GapRecorder.class));
        when(testRunnerFactory.createStateBroadcaster(anyLong(), any()))
                .thenReturn(mock(TestStateBroadcaster.class));
        when(testRunnerFactory.createStatusPersister(anyLong(), any(), any(), any()))
                .thenReturn(mock(TestResultStatusPersister.class));
    }

    private TestResult testResult(TestType type) {
        TestParameter parameter = new TestParameter();
        parameter.type = type;

        TestResult result = new TestResult();
        result.setId(7L);
        result.testParameter = parameter;
        return result;
    }

    /** {@code running} is cleared last in the runner's finally, after the log has been closed. */
    private void awaitRunEnd() throws InterruptedException {
        await(() -> !runner.isRunning());
    }

    private void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + RUN_END_TIMEOUT_MS;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private Object getField(String name) throws Exception {
        Field field = TestRunnerThread.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(runner);
    }

    /** Run-scoped state the runner only ever assigns itself; reflection is how a test can stage it. */
    private void setField(String name, Object value) throws Exception {
        Field field = TestRunnerThread.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(runner, value);
    }
}
