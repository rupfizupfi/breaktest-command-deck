package ch.rupfizupfi.deck.testrunner;

import ch.rupfizupfi.deck.data.RunStatus;
import ch.rupfizupfi.deck.data.TestResult;
import ch.rupfizupfi.deck.data.TestResultRepository;
import jakarta.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Closes the books on runs that a crash left open: every row still in a non-terminal
 * {@link RunStatus} belongs to a dead process, so it is swept to {@link RunStatus#ABORTED} with a
 * marker. The drive is not this class's business: {@link BootDeEnergizer} switches it off ahead of
 * the database, so nothing here can delay that.
 * <p>
 * The sweep runs on its own thread from {@link ApplicationReadyEvent}, and retries a failing query on
 * a bounded schedule ({@link #RETRY_DELAYS_MS}), so a link that drops between the schema validation
 * and the sweep still gets the stranded rows swept without a reboot (BL-253). A link that is down at
 * boot never gets here: Flyway and the schema validation fail the boot first. A query that hangs
 * rather than fails is not retried and holds the sweep until a restart, since nothing bounds a
 * query's socket. {@link BootDeEnergizeGate} stays closed until the sweep is done or has given up: a
 * row of a run started meanwhile would be {@code IN_PROGRESS} too, and nothing on the row tells it
 * from an orphan.
 */
@Component
public class StartupRecoveryRunner {

    private static final Logger logger = LoggerFactory.getLogger(StartupRecoveryRunner.class);

    private static final String ORPHAN_ABORT_REASON =
            "the process running this test did not shut down cleanly; status swept on the next boot";

    static final String PURPOSE = "the boot's sweep of interrupted runs (it retries while the database"
            + " is unreachable)";

    private static final List<RunStatus> NON_TERMINAL = List.of(RunStatus.IN_PROGRESS, RunStatus.INTERRUPTED);

    /**
     * The pause before each retry of a failed sweep query, 170 s in all: long enough to ride out a
     * dropped link, short enough that Starts are not refused for long while it lasts. Each of the six
     * attempts can also wait out the pool's connection timeout (Hikari's default 30 s, set nowhere
     * here), so Starts are refused for up to about 6 min before the sweep gives up.
     */
    static final long[] RETRY_DELAYS_MS = {5_000, 15_000, 30_000, 60_000, 60_000};

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final TestResultRepository repository;
    private final ObjectMapper objectMapper;
    private final long[] retryDelaysMs;
    private final Sleeper sleeper;
    private final Executor launcher;

    /** Taken at construction, before the web server takes requests, so no Start slips ahead. */
    private final CountDownLatch gateToken;

    @Autowired
    public StartupRecoveryRunner(TestResultRepository repository, ObjectMapper objectMapper) {
        this(repository, objectMapper, RETRY_DELAYS_MS, Thread::sleep,
                sweep -> Thread.ofPlatform().daemon().name("startup-orphan-sweep").start(sweep));
    }

    StartupRecoveryRunner(TestResultRepository repository,
                          ObjectMapper objectMapper,
                          long[] retryDelaysMs,
                          Sleeper sleeper,
                          Executor launcher) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.retryDelaysMs = retryDelaysMs.clone();
        this.sleeper = sleeper;
        this.launcher = launcher;
        this.gateToken = BootDeEnergizeGate.begin(PURPOSE);
    }

    /**
     * For tests.
     *
     * @return true once the sweep is done or has given up
     */
    boolean awaitSwept(long timeoutMs) throws InterruptedException {
        return gateToken.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    @EventListener
    public void onApplicationReady(ApplicationReadyEvent event) {
        try {
            launcher.execute(this::sweep);
        } catch (Throwable t) {
            logger.error("could not start the orphan sweep, it is SKIPPED until the next boot", t);
            BootDeEnergizeGate.complete(gateToken);
        }
    }

    private void sweep() {
        try {
            List<TestResult> orphans = queryWithRetry();
            if (orphans != null) {
                int swept = abortAll(orphans);
                if (swept > 0) {
                    logger.warn("{} interrupted run(s) recovered", swept);
                }
            }
        } finally {
            BootDeEnergizeGate.complete(gateToken);
        }
    }

    /**
     * @return the orphans, or null once the query failed on every attempt
     */
    private @Nullable List<TestResult> queryWithRetry() {
        int attempts = retryDelaysMs.length + 1;
        for (int attempt = 1; ; attempt++) {
            try {
                return repository.findByRunStatusIn(NON_TERMINAL);
            } catch (Exception e) {
                if (attempt == attempts) {
                    logger.error("could not query for interrupted runs in {} attempts, the orphan sweep is"
                            + " SKIPPED until the next boot: rows left {} stay so", attempts, NON_TERMINAL, e);
                    return null;
                }
                long delay = retryDelaysMs[attempt - 1];
                logger.warn("could not query for interrupted runs (attempt {} of {}), retrying the orphan"
                        + " sweep in {} ms: {}", attempt, attempts, delay, e.toString());
                try {
                    sleeper.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    logger.error("the orphan sweep was interrupted while retrying, it is SKIPPED until the"
                            + " next boot: rows left {} stay so", NON_TERMINAL, e);
                    return null;
                }
            }
        }
    }

    /**
     * @return how many rows were swept
     */
    private int abortAll(List<TestResult> orphans) {
        int swept = 0;
        for (TestResult orphan : orphans) {
            try {
                RunStatus previous = orphan.runStatus;
                orphan.runStatus = RunStatus.ABORTED;
                orphan.interruptionLog = appendOrphanMarker(orphan.interruptionLog, previous);
                repository.save(orphan);
                swept++;
                logger.warn("test result {} was left in {} by a process that did not shut down cleanly,"
                        + " marked ABORTED", orphan.getId(), previous);
            } catch (Exception e) {
                // One unsaveable row must not strand the others.
                logger.error("could not mark interrupted test result {} as aborted", orphan.getId(), e);
            }
        }
        return swept;
    }

    /**
     * Merges the marker into the existing {@code interruptionLog} object instead of concatenating
     * onto it, so the column stays one parseable JSON document. Content that does not parse as an
     * object is preserved verbatim under {@code previousLog}.
     */
    private String appendOrphanMarker(@Nullable String existing, @Nullable RunStatus previous) {
        Map<String, Object> root = null;
        if (existing != null && !existing.isBlank()) {
            try {
                root = objectMapper.readValue(existing, new TypeReference<Map<String, Object>>() {
                });
            } catch (Exception e) {
                logger.debug("interruptionLog is not a JSON object, keeping it verbatim", e);
            }
        }
        if (root == null) {
            root = new LinkedHashMap<>();
            if (existing != null && !existing.isBlank()) {
                root.put("previousLog", existing);
            }
        }

        var marker = new LinkedHashMap<String, Object>();
        marker.put("event", "orphan-abort");
        marker.put("at", System.currentTimeMillis());
        marker.put("previousStatus", previous == null ? null : previous.name());
        marker.put("reason", ORPHAN_ABORT_REASON);

        List<Object> events = new ArrayList<>();
        if (root.get("events") instanceof List<?> previousEvents) {
            events.addAll(previousEvents);
        }
        events.add(marker);
        root.put("events", events);

        return objectMapper.writeValueAsString(root);
    }
}
