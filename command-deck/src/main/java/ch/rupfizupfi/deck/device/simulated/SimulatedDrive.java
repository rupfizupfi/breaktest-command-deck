package ch.rupfizupfi.deck.device.simulated;

import ch.rupfizupfi.deck.device.api.DriveLinkState;
import ch.rupfizupfi.deck.device.api.DriveLinkSubscription;
import ch.rupfizupfi.deck.device.api.support.GatedDrive;
import ch.rupfizupfi.deck.device.api.support.LaneDeadlines;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * A drive handle onto the shared {@link SimulatedBench}, gated like a 1.5.0 driver: device-api's
 * {@link GatedDrive} over {@link SimulatedDriveOperations}, so the simulated bench runs the same
 * scheduler, lanes and deadlines the CFW11 driver will. Like that driver it feeds the link watchdog
 * it armed ({@link SimulatedLinkKeepAlive}), so a run needs no keep-alive from the deck.
 * <p>
 * Handles are per-{@code open()} and independently closeable, so the safe-stop escalation's tier 2
 * is exercised for real. Each has its own daemon I/O thread, {@code simulated-drive-io-<n>}, and
 * once armed a virtual keep-alive thread named after it.
 * <p>
 * It reports its link (contract 1.8.0) from {@link SimulatedFault#DRIVE_REMOVED}: DOWN while the
 * fault holds the drive off the bus, on a {@code -link} thread of its own.
 */
public class SimulatedDrive extends GatedDrive {

    /**
     * STOP is the contract's 1500 ms. The others stand in until the CFW11 driver derives its own
     * from the vendor timeouts (100 ms per reply, 500 ms for a handle's first write): a read is one
     * transaction, a control or setpoint write one or two, a CFG change a read-back besides.
     */
    static final LaneDeadlines DEADLINES = LaneDeadlines.of(Duration.ofMillis(1000), Duration.ofMillis(1000),
            Duration.ofMillis(2000), Duration.ofMillis(500));

    private static final AtomicInteger HANDLES = new AtomicInteger();

    private final SimulatedLinkKeepAlive keepAlive;

    /** Follows {@link SimulatedFault#DRIVE_REMOVED}, written on the notifier thread once it was told. */
    private volatile DriveLinkState link = DriveLinkState.UP;
    /** The last state handed to the notifier; guarded by this. */
    private DriveLinkState announced = DriveLinkState.UP;
    private final List<Consumer<DriveLinkState>> linkListeners = new CopyOnWriteArrayList<>();
    /** The provider thread that delivers link changes, one at a time and in order, never the I/O thread. */
    private final ExecutorService linkNotifier;
    private final Runnable stopWatchingBus;

    SimulatedDrive(SimulatedBench bench, SimulatedFaultSwitches faults) {
        this(bench, faults, new SimulatedLinkKeepAlive());
    }

    private SimulatedDrive(SimulatedBench bench, SimulatedFaultSwitches faults, SimulatedLinkKeepAlive keepAlive) {
        super(new SimulatedDriveOperations(bench, faults, keepAlive),
                "simulated-drive-io-" + HANDLES.incrementAndGet(), DEADLINES);
        this.keepAlive = keepAlive;
        keepAlive.bind(ioThreadName() + "-keepalive", () -> async().getMotorSpeedValueAsRpm());
        this.linkNotifier = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon().name(ioThreadName() + "-link").factory());
        this.stopWatchingBus = faults.watchDriveBus(present -> linkChanged(
                present ? DriveLinkState.UP : DriveLinkState.DOWN));
        if (faults.driveRemoved()) {
            linkChanged(DriveLinkState.DOWN);
        }
    }

    /**
     * Reconnecting is instant here: the handle answers again as soon as the drive is back, with no
     * stop held for it and nothing re-energized.
     */
    private synchronized void linkChanged(DriveLinkState state) {
        if (announced == state) {
            return;
        }
        announced = state;
        try {
            linkNotifier.execute(() -> {
                for (Consumer<DriveLinkState> listener : linkListeners) {
                    try {
                        listener.accept(state);
                    } catch (RuntimeException e) {
                        LoggerFactory.getLogger(SimulatedDrive.class).warn("link listener failed on {}", state, e);
                    }
                }
                // After the listeners, so whoever reads the new state can count on them having heard it.
                link = state;
            });
        } catch (RejectedExecutionException e) {
            // Closed: nobody is listening any more.
            link = state;
        }
    }

    @Override
    public DriveLinkState linkState() {
        return link;
    }

    @Override
    public DriveLinkSubscription addLinkStateListener(Consumer<DriveLinkState> listener) {
        linkListeners.add(Objects.requireNonNull(listener, "listener"));
        return () -> linkListeners.remove(listener);
    }

    @Override
    public void close() {
        try {
            super.close();
        } finally {
            stopWatchingBus.run();
            linkListeners.clear();
            linkNotifier.shutdown();
        }
    }

    /** This handle's watchdog feed, for a test. */
    SimulatedLinkKeepAlive keepAlive() {
        return keepAlive;
    }
}
