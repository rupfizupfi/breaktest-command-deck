package ch.rupfizupfi.deck.testrunner;

import ch.rupfizupfi.deck.data.RunStatus;
import ch.rupfizupfi.deck.data.TestResult;
import ch.rupfizupfi.deck.data.TestResultRepository;
import jakarta.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Mirrors the run's state machine into {@code test_result}: {@link RunStatus} for querying, and a
 * JSON {@code interruptionLog} document for the post-incident read.
 * <p>
 * The log is an object rather than an array so it can carry the applied {@link RecoveryGates},
 * without which the transitions cannot be audited later.
 * <p>
 * A database that cannot be reached never touches the run (OQ-61, owner 2026-10-18): the run
 * finishes, and the newest status is retried until the link is back. Only the newest is kept -
 * every document is a superset of the one before - so a slow link writes fewer documents, never an
 * older one after a newer. A result may be run again: the newer run's persister claims the row, and
 * an older one still retrying drops its write rather than put its run back over the newer one.
 * <p>
 * A deck that exits with a write still pending loses it. If an earlier status of that run had
 * landed, the row is IN_PROGRESS or INTERRUPTED and the next boot's orphan sweep marks it ABORTED
 * ({@link StartupRecoveryRunner}); if none had, the row keeps the status it had before the run.
 * <p>
 * One instance per run.
 */
public class TestResultStatusPersister implements TestStateListener {

    private static final Logger logger = LoggerFactory.getLogger(TestResultStatusPersister.class);

    /** Bumped when the document shape changes, so a reader can tell old rows apart. */
    private static final int SCHEMA_VERSION = 2;

    /** Waits between retries of a failed write; the last one repeats for as long as the deck runs. */
    static final List<Duration> RETRY_BACKOFF = List.of(Duration.ofSeconds(1), Duration.ofSeconds(2),
            Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(60));

    /** Where the writes run; see {@link StatusPersistScheduler}. */
    public interface Scheduler {
        /**
         * Runs the task on the one write thread, in submission order.
         *
         * @throws RejectedExecutionException when shutting down
         */
        void execute(Runnable task);

        /**
         * Runs the task on the write thread after the delay, without holding that thread meanwhile.
         *
         * @throws RejectedExecutionException when shutting down
         */
        void schedule(Runnable task, Duration delay);

        /**
         * Makes the caller the newest writer of that row; every earlier claim on it is superseded.
         *
         * @return the claim to pass to {@link #holdsClaim}
         */
        long claim(long testResultId);

        /** Whether {@code claim} is still the newest on that row. */
        boolean holdsClaim(long testResultId, long claim);
    }

    private final long testResultId;
    private final TestResultRepository repository;
    private final ObjectMapper objectMapper;
    private final Scheduler scheduler;
    private final @Nullable RecoveryGates gates;
    private final IntSupplier gapCount;
    /** Taken at construction, before this run's first write is queued behind any older run's. */
    private final long claim;

    /**
     * Per stream: {@code Device.reset()} opens a new stream at zero, so each entry carries the drops
     * of the stream live at that transition.
     */
    private final LongSupplier droppedSampleCount;

    /**
     * Accumulated here and re-serialized on every transition; reading the column back to append would
     * race between threads and drop transitions.
     */
    private final List<TransitionEntry> transitions = new ArrayList<>();
    /** Guarded by {@link #transitions}; null until a transition maps to a status. */
    private @Nullable RunStatus latestStatus;

    /** The newest write not yet landed. Set under {@link #transitions}, so it only ever moves forward. */
    private final AtomicReference<PendingWrite> pending = new AtomicReference<>();

    // Confined to the scheduler's write thread.
    private boolean retryScheduled;
    private int retries;
    private int failedAttempts;
    private long outageSinceMillis;

    public TestResultStatusPersister(long testResultId,
                                     TestResultRepository repository,
                                     ObjectMapper objectMapper,
                                     Scheduler scheduler,
                                     @Nullable RecoveryGates gates,
                                     IntSupplier gapCount,
                                     LongSupplier droppedSampleCount) {
        this.testResultId = testResultId;
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.scheduler = scheduler;
        this.gates = gates;
        this.gapCount = gapCount;
        this.droppedSampleCount = droppedSampleCount;
        this.claim = scheduler.claim(testResultId);
    }

    /**
     * Serializes on the caller's thread but never persists on it: SENSOR_LOST arrives on the
     * measurement thread, which a database timeout must not block.
     */
    @Override
    public void onTransition(TestStateMachine.TransitionRecord record) {
        try {
            synchronized (transitions) {
                transitions.add(new TransitionEntry(record.sequence(), name(record.from()),
                        name(record.to()), record.atEpochMillis(), record.reason(), record.actor()));
                RunStatus status = mapStatus(record.to());
                if (status != null) {
                    latestStatus = status;
                }
                // Under the append lock, so the document always includes its own transition.
                String document = objectMapper.writeValueAsString(new LogDocument(
                        SCHEMA_VERSION, gates, List.copyOf(transitions), gapCount.getAsInt(),
                        droppedSampleCount.getAsLong()));
                pending.set(new PendingWrite(latestStatus, document));
            }
            scheduler.execute(this::flush);
        } catch (Exception e) {
            // Must not escape into the fan-out on the incident path. JacksonException (unchecked in
            // Jackson 3) and RejectedExecutionException both land here.
            logger.error("failed to record state transition {} for test result {}", record, testResultId, e);
        }
    }

    /** The document still waiting for the database, null once it landed. */
    @Nullable String pendingDocument() {
        PendingWrite write = pending.get();
        return write == null ? null : write.document();
    }

    private void flush() {
        PendingWrite write = pending.getAndSet(null);
        if (write == null) {
            return;
        }
        if (!scheduler.holdsClaim(testResultId, claim)) {
            logger.warn("run status {} for test result {} is dropped: a newer run of that result has started"
                    + " and the row reports that one; the run log keeps this run's outcome", write.status(),
                    testResultId);
            endOutage();
            return;
        }
        boolean landed;
        try {
            landed = persist(write);
        } catch (RuntimeException e) {
            // A transition that arrived during the attempt is newer and stays.
            pending.compareAndSet(null, write);
            onWriteFailed(write, e);
            return;
        }
        if (landed) {
            onWriteLanded();
        } else {
            endOutage();
        }
    }

    private void retry() {
        retryScheduled = false;
        flush();
    }

    /**
     * A missing row is dropped, not retried: it is gone with the link up.
     *
     * @return whether the write landed
     */
    private boolean persist(PendingWrite write) {
        TestResult result = repository.findById(testResultId).orElse(null);
        if (result == null) {
            logger.error("test result {} is gone, dropping its state transitions", testResultId);
            return false;
        }
        if (write.status() != null) {
            result.runStatus = write.status();
        }
        result.interruptionLog = write.document();
        repository.save(result);
        return true;
    }

    /** Logs once per outage, not per attempt: an outage of hours retries every minute. */
    private void onWriteFailed(PendingWrite write, RuntimeException e) {
        failedAttempts++;
        if (outageSinceMillis == 0) {
            outageSinceMillis = System.currentTimeMillis();
            logger.warn("could not write run status {} for test result {}; the run goes on and the write is"
                    + " retried until the database is back", write.status(), testResultId, e);
        }
        if (retryScheduled) {
            return;
        }
        Duration delay = RETRY_BACKOFF.get(Math.min(retries, RETRY_BACKOFF.size() - 1));
        try {
            scheduler.schedule(this::retry, delay);
            retries++;
            retryScheduled = true;
        } catch (RejectedExecutionException rejected) {
            logger.error("run status {} for test result {} is lost: the deck is shutting down with the database"
                    + " unreachable; the next boot marks the run ABORTED if an earlier status of it had landed,"
                    + " otherwise the row keeps its status from before the run", write.status(), testResultId);
        }
    }

    private void onWriteLanded() {
        if (outageSinceMillis != 0) {
            logger.info("run status for test result {} written after {} failed attempt(s) over {} ms",
                    testResultId, failedAttempts, System.currentTimeMillis() - outageSinceMillis);
        }
        endOutage();
    }

    private void endOutage() {
        outageSinceMillis = 0;
        failedAttempts = 0;
        retries = 0;
    }

    /** Null means "leave the stored status alone", which is IDLE only — see {@link RunStatus}. */
    private @Nullable RunStatus mapStatus(TestState state) {
        return switch (state) {
            case STARTING, RUNNING, RESUMING, STOPPING -> RunStatus.IN_PROGRESS;
            case SENSOR_LOST, SAFE_HOLD -> RunStatus.INTERRUPTED;
            // Decided now: the gap counter is gone once the process is.
            case FINISHED -> gapCount.getAsInt() > 0 ? RunStatus.COMPLETED_WITH_GAPS : RunStatus.COMPLETED;
            case ABORTED -> RunStatus.ABORTED;
            case FAULT -> RunStatus.FAULT;
            case IDLE -> null;
        };
    }

    private static @Nullable String name(@Nullable TestState state) {
        return state == null ? null : state.name();
    }

    /** {@code status} is the newest one any transition so far mapped to, null for none yet. */
    private record PendingWrite(@Nullable RunStatus status, String document) {
    }

    private record TransitionEntry(long seq, @Nullable String from, String to, long at,
                                   @Nullable String reason, @Nullable String actor) {
    }

    private record LogDocument(int schema, @Nullable RecoveryGates gates,
                               List<TransitionEntry> transitions, int gapCount,
                               long droppedSampleCount) {
    }
}
