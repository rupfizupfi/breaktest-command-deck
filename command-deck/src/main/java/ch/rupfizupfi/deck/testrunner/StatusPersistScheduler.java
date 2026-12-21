package ch.rupfizupfi.deck.testrunner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The one thread every run's {@link TestResultStatusPersister} writes on, application-scoped so a
 * write still retrying for a finished run outlives that run (OQ-61). Single-threaded: each save
 * overwrites the whole document, so concurrent saves of one row could regress it. Across runs of the
 * same result, the newest run's claim on the row decides who may still write it.
 * <p>
 * Retries wait on a separate timer thread, so a row in backoff never holds the writer from the next
 * run's live transitions. Both threads are daemons: a write retrying against a database that is gone
 * must not keep the JVM alive. {@link #stop()} gives every retry still waiting out its backoff one
 * immediate attempt, then all queued saves {@link #STOP_BOUND_MS} in total to land, then interrupts
 * the one in flight and drops the rest.
 */
@Component
public class StatusPersistScheduler implements TestResultStatusPersister.Scheduler, SmartLifecycle {

    private static final Logger logger = LoggerFactory.getLogger(StatusPersistScheduler.class);

    static final long STOP_BOUND_MS = 2_000;

    private final long stopBoundMs;
    private final ThreadPoolExecutor writer;
    private final ScheduledExecutorService timer;
    /** Retries still waiting out their backoff; the timer or {@link #stop()} takes each one out. */
    private final Set<Waiting> waiting = ConcurrentHashMap.newKeySet();
    private final Map<Long, Long> claims = new ConcurrentHashMap<>();
    private final AtomicLong nextClaim = new AtomicLong();
    private volatile boolean running;

    /** Compared by identity: the same task may wait twice. */
    private static final class Waiting {
        private final Runnable task;

        private Waiting(Runnable task) {
            this.task = task;
        }
    }

    @Autowired
    public StatusPersistScheduler() {
        this(STOP_BOUND_MS);
    }

    StatusPersistScheduler(long stopBoundMs) {
        this.stopBoundMs = stopBoundMs;
        this.writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                r -> Thread.ofPlatform().daemon().name("test-status-persist").unstarted(r));
        this.timer = Executors.newSingleThreadScheduledExecutor(
                r -> Thread.ofPlatform().daemon().name("test-status-retry").unstarted(r));
    }

    @Override
    public void execute(Runnable task) {
        writer.execute(task);
    }

    @Override
    public void schedule(Runnable task, Duration delay) {
        Waiting entry = new Waiting(task);
        waiting.add(entry);
        try {
            timer.schedule(() -> {
                if (waiting.remove(entry)) {
                    handOffDueRetry(task);
                }
            }, delay.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            waiting.remove(entry);
            throw e;
        }
    }

    private void handOffDueRetry(Runnable task) {
        try {
            writer.execute(task);
        } catch (RejectedExecutionException e) {
            // Fell due while stop() was already past handing the waiting retries over.
            logger.error("a run status retry fell due during shutdown and is lost");
        }
    }

    @Override
    public long claim(long testResultId) {
        long claim = nextClaim.incrementAndGet();
        claims.put(testResultId, claim);
        return claim;
    }

    @Override
    public boolean holdsClaim(long testResultId, long claim) {
        return claims.getOrDefault(testResultId, claim) == claim;
    }

    @Override
    public void start() {
        running = true;
    }

    /**
     * Below {@link ShutdownSafeStop}'s phase, so the motor stop on shutdown never waits on the
     * database.
     */
    @Override
    public void stop() {
        running = false;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stopBoundMs);
        timer.shutdownNow();
        try {
            // Lets a retry that is falling due right now finish its hand-off before the writer closes.
            timer.awaitTermination(remainingNanos(deadline), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // One immediate attempt each, rather than dropping a write the link may already take.
        for (Waiting entry : waiting) {
            if (waiting.remove(entry)) {
                handOffDueRetry(entry.task);
            }
        }
        writer.shutdown();
        boolean drained;
        try {
            drained = writer.awaitTermination(remainingNanos(deadline), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            drained = false;
        }
        if (!drained) {
            int dropped = writer.shutdownNow().size();
            logger.error("run status writes did not land within {} ms of shutdown: the one in flight was cut"
                    + " off and {} queued one(s) are lost; the next boot marks a run ABORTED if an earlier"
                    + " status of it had landed, otherwise its row keeps the status from before the run, and"
                    + " the run log keeps the real outcome", stopBoundMs, dropped);
        }
    }

    private static long remainingNanos(long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return 0;
    }
}
