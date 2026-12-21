package ch.rupfizupfi.deck.testrunner;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import ch.rupfizupfi.deck.data.RunStatus;
import ch.rupfizupfi.deck.data.TestResult;
import ch.rupfizupfi.deck.data.TestResultRepository;
import ch.rupfizupfi.deck.device.HardwareModeInfo;
import ch.rupfizupfi.deck.device.api.ControlSource;
import ch.rupfizupfi.deck.device.api.Drive;
import ch.rupfizupfi.deck.device.api.DriveProvider;
import ch.rupfizupfi.deck.device.frequencyinverter.FrequencyInverterDevice;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The orphan sweep and its retry. Most tests run the sweep on the calling thread with no retry
 * pauses; the ones about threading use a real thread and synchronize on {@link BootDeEnergizeGate},
 * which the sweep thread opens last, with a bounded await.
 */
class StartupRecoveryRunnerTest {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private static final long[] NO_PAUSES = new long[StartupRecoveryRunner.RETRY_DELAYS_MS.length];

    private final TestResultRepository repository = mock(TestResultRepository.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final ListAppender<ILoggingEvent> log = new ListAppender<>();
    private final Logger runnerLogger = (Logger) LoggerFactory.getLogger(StartupRecoveryRunner.class);

    @BeforeEach
    void captureTheLog() {
        log.start();
        runnerLogger.addAppender(log);
    }

    @AfterEach
    void leaveTheGateOpen() {
        runnerLogger.detachAppender(log);
        // Process-wide: a test that left it closed would hold back the starts of TestRunnerThreadTest.
        BootDeEnergizeGate.resetForTests();
    }

    /** On the calling thread, retrying at once. */
    private StartupRecoveryRunner runner() {
        return new StartupRecoveryRunner(repository, mapper, NO_PAUSES, millis -> {
        }, Runnable::run);
    }

    /** As the context wires it: its own daemon thread and the production pauses. */
    private StartupRecoveryRunner threadedRunner() {
        return new StartupRecoveryRunner(repository, mapper);
    }

    private static void awaitTheGate() throws InterruptedException {
        assertThat(BootDeEnergizeGate.awaitReady(5000))
                .as("the boot tasks finished")
                .isTrue();
    }

    private static TestResult orphan(long id, RunStatus status, String interruptionLog) {
        TestResult result = new TestResult();
        result.setId(id);
        result.runStatus = status;
        result.interruptionLog = interruptionLog;
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> eventsOf(Map<String, Object> log) {
        return (List<Map<String, Object>>) log.get("events");
    }

    private List<ILoggingEvent> errors() {
        return log.list.stream().filter(event -> event.getLevel() == Level.ERROR).toList();
    }

    @ParameterizedTest
    @EnumSource(RunStatus.class)
    void sweepQueriesAStatusExactlyWhenItIsNonTerminal(RunStatus status) {
        List<Collection<RunStatus>> queries = new ArrayList<>();
        when(repository.findByRunStatusIn(anyCollection())).thenAnswer(invocation -> {
            queries.add(invocation.getArgument(0));
            return List.of();
        });

        runner().onApplicationReady(null);

        // Exhaustive switch, no default: a new RunStatus fails compilation here until someone
        // decides whether the boot sweep must pick it up.
        boolean expected = switch (status) {
            case IN_PROGRESS, INTERRUPTED -> true;
            case COMPLETED, COMPLETED_WITH_GAPS, ABORTED, FAULT -> false;
        };
        assertThat(queries).hasSize(1);
        assertThat(queries.getFirst().contains(status)).isEqualTo(expected);
    }

    @Test
    void everySweptRowIsSavedAsAborted() {
        TestResult inProgress = orphan(1L, RunStatus.IN_PROGRESS, null);
        TestResult interrupted = orphan(2L, RunStatus.INTERRUPTED, null);
        when(repository.findByRunStatusIn(anyCollection()))
                .thenReturn(List.of(inProgress, interrupted));

        runner().onApplicationReady(null);

        verify(repository).save(inProgress);
        verify(repository).save(interrupted);
        assertThat(inProgress.runStatus).isEqualTo(RunStatus.ABORTED);
        assertThat(interrupted.runStatus).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void oneUnsaveableRowDoesNotStrandTheOthers() {
        TestResult first = orphan(1L, RunStatus.IN_PROGRESS, null);
        TestResult failing = orphan(2L, RunStatus.IN_PROGRESS, null);
        TestResult third = orphan(3L, RunStatus.INTERRUPTED, null);
        when(repository.findByRunStatusIn(anyCollection()))
                .thenReturn(List.of(first, failing, third));
        when(repository.save(failing)).thenThrow(new RuntimeException("row is gone"));

        assertThatCode(() -> runner().onApplicationReady(null))
                .doesNotThrowAnyException();

        verify(repository).save(first);
        verify(repository).save(third);
        assertThat(first.runStatus).isEqualTo(RunStatus.ABORTED);
        assertThat(third.runStatus).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void markerOnARowWithNoLogIsASingleEventDocument() {
        TestResult row = orphan(1L, RunStatus.IN_PROGRESS, null);
        when(repository.findByRunStatusIn(anyCollection())).thenReturn(List.of(row));

        runner().onApplicationReady(null);

        Map<String, Object> log = mapper.readValue(row.interruptionLog, MAP);
        assertThat(log).doesNotContainKey("previousLog");
        List<Map<String, Object>> events = eventsOf(log);
        assertThat(events).hasSize(1);
        Map<String, Object> marker = events.getFirst();
        assertThat(marker.get("event")).isEqualTo("orphan-abort");
        assertThat(marker.get("previousStatus")).isEqualTo("IN_PROGRESS");
        assertThat(marker.get("at")).isInstanceOf(Number.class);
        assertThat((String) marker.get("reason")).isNotBlank();
    }

    @Test
    void markerLeavesARealPersisterDocumentIntactAndLandsInEvents() {
        // A crashed run's TestResultStatusPersister LogDocument. The marker goes into `events`,
        // never into the state machine's own `transitions`.
        String existing = "{\"schema\":1,"
                + "\"gates\":{\"reconnectWindowMillis\":10000,\"backoffMillis\":[1000],"
                + "\"safeHoldTimeoutMillis\":60000,\"maxHoldForResumeMillis\":30000,"
                + "\"plausibilityGateMillis\":100,\"driftFraction\":0.02,\"maxLossesPerRun\":2,"
                + "\"minEnvelopeNewton\":1000.0,\"resumeEnabled\":true},"
                + "\"transitions\":["
                + "{\"seq\":1,\"from\":\"IDLE\",\"to\":\"STARTING\",\"at\":1700000000000,"
                + "\"reason\":null,\"actor\":\"operator\"},"
                + "{\"seq\":2,\"from\":\"RUNNING\",\"to\":\"SENSOR_LOST\",\"at\":1700000001000,"
                + "\"reason\":\"stream ended\",\"actor\":\"loadcell-thread\"}],"
                + "\"gapCount\":1}";
        TestResult row = orphan(1L, RunStatus.INTERRUPTED, existing);
        when(repository.findByRunStatusIn(anyCollection())).thenReturn(List.of(row));

        runner().onApplicationReady(null);

        // The column must stay ONE parseable JSON document - readValue of the whole string
        // proves there is no second object concatenated onto the first.
        Map<String, Object> log = mapper.readValue(row.interruptionLog, MAP);
        Map<String, Object> original = mapper.readValue(existing, MAP);
        assertThat(log.get("schema")).isEqualTo(original.get("schema"));
        assertThat(log.get("gates")).isEqualTo(original.get("gates"));
        assertThat(log.get("transitions")).isEqualTo(original.get("transitions"));
        assertThat(log.get("gapCount")).isEqualTo(original.get("gapCount"));
        assertThat(log).doesNotContainKey("previousLog");
        List<Map<String, Object>> events = eventsOf(log);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().get("event")).isEqualTo("orphan-abort");
        assertThat(events.getFirst().get("previousStatus")).isEqualTo("INTERRUPTED");
    }

    @Test
    void aSecondSweepAppendsToTheEventsArrayInsteadOfReplacingIt() {
        // The sweep is the only producer of `events`, so merging into an existing array is
        // exercised by sweeping the same row twice.
        TestResult row = orphan(1L, RunStatus.IN_PROGRESS, null);
        when(repository.findByRunStatusIn(anyCollection())).thenReturn(List.of(row));
        runner().onApplicationReady(null);

        row.runStatus = RunStatus.INTERRUPTED;
        runner().onApplicationReady(null);

        Map<String, Object> log = mapper.readValue(row.interruptionLog, MAP);
        assertThat(log).doesNotContainKey("previousLog");
        List<Map<String, Object>> events = eventsOf(log);
        assertThat(events).hasSize(2);
        assertThat(events.getFirst().get("event")).isEqualTo("orphan-abort");
        assertThat(events.getFirst().get("previousStatus")).isEqualTo("IN_PROGRESS");
        assertThat(events.getLast().get("event")).isEqualTo("orphan-abort");
        assertThat(events.getLast().get("previousStatus")).isEqualTo("INTERRUPTED");
    }

    @Test
    void nonJsonLogIsPreservedVerbatimNeverDiscarded() {
        String garbage = "log written by an unknown earlier version {{{";
        TestResult row = orphan(1L, RunStatus.IN_PROGRESS, garbage);
        when(repository.findByRunStatusIn(anyCollection())).thenReturn(List.of(row));

        runner().onApplicationReady(null);

        Map<String, Object> log = mapper.readValue(row.interruptionLog, MAP);
        assertThat(log.get("previousLog")).isEqualTo(garbage);
        List<Map<String, Object>> events = eventsOf(log);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().get("event")).isEqualTo("orphan-abort");
    }

    @Test
    void failingQueryStillDeEnergizes() throws Exception {
        // The de-energize is BootDeEnergizer's and needs no database; the sweep failing beside it
        // changes nothing about it.
        when(repository.findByRunStatusIn(anyCollection()))
                .thenThrow(new RuntimeException("database not reachable"));
        DriveProvider driveProvider = mock(DriveProvider.class);
        Drive drive = mock(Drive.class);
        when(driveProvider.open()).thenReturn(drive);
        FrequencyInverterDevice device = new FrequencyInverterDevice(driveProvider);

        var deEnergizer = new BootDeEnergizer(() -> device, new HardwareModeInfo("real"), true,
                d -> ControlSource.LOCAL);
        assertThatCode(() -> runner().onApplicationReady(null)).doesNotThrowAnyException();
        awaitTheGate();

        assertThat(deEnergizer.awaitDone(0)).isTrue();
        verify(repository, never()).save(any());
        verify(drive).stop();
    }

    /** BL-249: a hung database link must not hold the motor energized. */
    @Test
    @Timeout(20)
    void aBlockedSweepQueryDoesNotHoldTheDeEnergize() throws Exception {
        TestResult inProgress = orphan(1L, RunStatus.IN_PROGRESS, null);
        TestResult interrupted = orphan(2L, RunStatus.INTERRUPTED, null);
        CountDownLatch inQuery = new CountDownLatch(1);
        CountDownLatch linkBack = new CountDownLatch(1);
        when(repository.findByRunStatusIn(anyCollection())).thenAnswer(invocation -> {
            inQuery.countDown();
            linkBack.await(15, TimeUnit.SECONDS);
            return List.of(inProgress, interrupted);
        });
        DriveProvider driveProvider = mock(DriveProvider.class);
        Drive drive = mock(Drive.class);
        when(driveProvider.open()).thenReturn(drive);
        FrequencyInverterDevice device = new FrequencyInverterDevice(driveProvider);

        threadedRunner().onApplicationReady(null);
        assertThat(inQuery.await(5, TimeUnit.SECONDS)).as("the sweep is inside the query").isTrue();

        var deEnergizer = new BootDeEnergizer(() -> device, new HardwareModeInfo("real"), true,
                d -> ControlSource.LOCAL);

        assertThat(deEnergizer.awaitDone(5000)).as("the de-energize finished while the query hangs").isTrue();
        verify(drive).stop();
        assertThat(linkBack.getCount()).as("the query is still blocked").isEqualTo(1);
        // The sweep still holds Starts back: a run started now would be swept with the orphans.
        assertThat(BootDeEnergizeGate.isPending()).isTrue();

        linkBack.countDown();
        awaitTheGate();
        verify(repository).save(inProgress);
        verify(repository).save(interrupted);
        assertThat(inProgress.runStatus).isEqualTo(RunStatus.ABORTED);
        assertThat(interrupted.runStatus).isEqualTo(RunStatus.ABORTED);
    }

    /** BL-253: a link that is down at boot and back later gets the rows swept without a reboot. */
    @Test
    void aQueryThatFailsAtFirstIsRetriedAndSweeps() {
        TestResult inProgress = orphan(1L, RunStatus.IN_PROGRESS, null);
        TestResult interrupted = orphan(2L, RunStatus.INTERRUPTED, null);
        when(repository.findByRunStatusIn(anyCollection()))
                .thenThrow(new RuntimeException("database not reachable"))
                .thenThrow(new RuntimeException("database not reachable"))
                .thenReturn(List.of(inProgress, interrupted));

        runner().onApplicationReady(null);

        verify(repository, times(3)).findByRunStatusIn(anyCollection());
        assertThat(inProgress.runStatus).isEqualTo(RunStatus.ABORTED);
        assertThat(interrupted.runStatus).isEqualTo(RunStatus.ABORTED);
        assertThat(errors()).isEmpty();
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    @Test
    void theRetriesPauseOnTheSchedule() {
        when(repository.findByRunStatusIn(anyCollection()))
                .thenThrow(new RuntimeException("database not reachable"))
                .thenThrow(new RuntimeException("database not reachable"))
                .thenReturn(List.of());
        List<Long> pauses = new ArrayList<>();

        new StartupRecoveryRunner(repository, mapper, StartupRecoveryRunner.RETRY_DELAYS_MS, pauses::add,
                Runnable::run).onApplicationReady(null);

        assertThat(pauses).containsExactly(StartupRecoveryRunner.RETRY_DELAYS_MS[0],
                StartupRecoveryRunner.RETRY_DELAYS_MS[1]);
    }

    @Test
    void aPermanentlyFailingQueryGivesUpAfterTheBoundWithOneError() {
        when(repository.findByRunStatusIn(anyCollection()))
                .thenThrow(new RuntimeException("database not reachable"));

        assertThatCode(() -> runner().onApplicationReady(null)).doesNotThrowAnyException();

        verify(repository, times(NO_PAUSES.length + 1)).findByRunStatusIn(anyCollection());
        verify(repository, never()).save(any());
        assertThat(errors()).hasSize(1);
        assertThat(errors().getFirst().getFormattedMessage())
                .contains("orphan sweep is SKIPPED")
                .contains("IN_PROGRESS")
                .contains("INTERRUPTED");
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    @Test
    void anInterruptedRetryGivesUpWithOneErrorAndOpensTheGate() {
        when(repository.findByRunStatusIn(anyCollection()))
                .thenThrow(new RuntimeException("database not reachable"));

        new StartupRecoveryRunner(repository, mapper, NO_PAUSES, millis -> {
            throw new InterruptedException("shutting down");
        }, Runnable::run).onApplicationReady(null);

        assertThat(Thread.interrupted()).as("the interrupt is kept").isTrue();
        verify(repository, times(1)).findByRunStatusIn(anyCollection());
        assertThat(errors()).hasSize(1);
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    /** No Start can race the sweep: its row would be IN_PROGRESS and swept as an orphan. */
    @Test
    @Timeout(20)
    void theGateStaysClosedFromConstructionWhileTheSweepRetries() throws Exception {
        CountDownLatch pausing = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        when(repository.findByRunStatusIn(anyCollection()))
                .thenThrow(new RuntimeException("database not reachable"))
                .thenReturn(List.of());
        var runner = new StartupRecoveryRunner(repository, mapper, NO_PAUSES, millis -> {
            pausing.countDown();
            resume.await(15, TimeUnit.SECONDS);
        }, sweep -> Thread.ofPlatform().daemon().start(sweep));

        // Before ApplicationReadyEvent: the web server is already taking requests by then.
        assertThat(BootDeEnergizeGate.isPending()).isTrue();
        assertThat(BootDeEnergizeGate.pendingPurposes()).isEqualTo(StartupRecoveryRunner.PURPOSE);

        runner.onApplicationReady(null);
        assertThat(pausing.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(BootDeEnergizeGate.isPending()).isTrue();

        resume.countDown();
        awaitTheGate();
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    @Test
    void aSweepThatCannotStartOpensTheGate() {
        var runner = new StartupRecoveryRunner(repository, mapper, NO_PAUSES, millis -> {
        }, sweep -> {
            throw new IllegalStateException("no threads left");
        });

        assertThatCode(() -> runner.onApplicationReady(null)).doesNotThrowAnyException();

        assertThat(BootDeEnergizeGate.isPending()).isFalse();
        assertThat(errors()).hasSize(1);
    }

    @Test
    void theProductionLauncherSweepsOffTheCallingThread() throws Exception {
        List<String> threads = new ArrayList<>();
        when(repository.findByRunStatusIn(anyCollection())).thenAnswer(invocation -> {
            threads.add(Thread.currentThread().getName());
            return List.of();
        });

        threadedRunner().onApplicationReady(null);
        awaitTheGate();

        assertThat(threads).containsExactly("startup-orphan-sweep");
    }
}
