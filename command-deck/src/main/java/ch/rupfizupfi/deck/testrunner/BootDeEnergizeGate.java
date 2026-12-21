package ch.rupfizupfi.deck.testrunner;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Holds every Start back while a boot task is still pending: {@link BootDeEnergizer}'s de-energize,
 * so a run cannot energize the motor and then lose it to the de-energize mid-setup (H-13), and
 * {@link StartupRecoveryRunner}'s orphan sweep, so the sweep cannot mark a live run's row ABORTED.
 * <p>
 * Static because there is one boot per process, and because {@link TestRunnerThread} is built with
 * {@code new} by {@code TestRunnerFactory}, outside the reach of injection. Open when nothing is
 * pending.
 */
final class BootDeEnergizeGate {

    /** Each pending token and what it holds Starts back for, for the refusal text. */
    private static final Map<CountDownLatch, String> pending = new ConcurrentHashMap<>();

    private BootDeEnergizeGate() {
    }

    /**
     * Closes the gate until the returned token goes through {@link #complete}.
     *
     * @param purpose what the token waits for, as the refusal names it
     */
    static CountDownLatch begin(String purpose) {
        CountDownLatch token = new CountDownLatch(1);
        pending.put(token, purpose);
        return token;
    }

    /** Idempotent. A token only ever reopens its own share of the gate. */
    static void complete(CountDownLatch token) {
        token.countDown();
        pending.remove(token);
    }

    static boolean isPending() {
        return pending.keySet().stream().anyMatch(token -> token.getCount() > 0);
    }

    /** What the gate is still waiting for, joined with "; " for a message. */
    static String pendingPurposes() {
        // The values, not isPending(): a token can complete between a timed-out wait and this read.
        String purposes = String.join("; ", pending.values());
        return purposes.isEmpty() ? "a boot task" : purposes;
    }

    /**
     * @return true once no token is pending, false if one still is after {@code timeoutMs}
     */
    static boolean awaitReady(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        for (CountDownLatch token : List.copyOf(pending.keySet())) {
            if (!token.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                return false;
            }
        }
        return true;
    }

    /** For tests: the gate is process-wide, so a test that closed it must leave it open. */
    static void resetForTests() {
        for (CountDownLatch token : List.copyOf(pending.keySet())) {
            complete(token);
        }
    }
}
