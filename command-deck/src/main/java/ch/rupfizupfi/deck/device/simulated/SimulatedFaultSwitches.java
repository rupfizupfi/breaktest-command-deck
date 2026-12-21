package ch.rupfizupfi.deck.device.simulated;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Which faults the bench is currently injecting.
 * <p>
 * Process-scoped and never persisted, so no fault survives a restart.
 */
@Component
@ConditionalOnProperty(name = "deck.hardware.mode", havingValue = "simulated")
public class SimulatedFaultSwitches {

    private static final Logger logger = LoggerFactory.getLogger(SimulatedFaultSwitches.class);

    private final Set<SimulatedFault> active = Collections.synchronizedSet(EnumSet.noneOf(SimulatedFault.class));

    /**
     * Bumped whenever {@link SimulatedFault#DRIVE_STALE_HANDLE} is armed. A handle keeps the value it
     * was opened with, so tier 2's fresh handle succeeds where tier 1's fails.
     */
    private final AtomicLong driveGeneration = new AtomicLong();

    /** The open handles' watch on the bus, for {@link SimulatedFault#DRIVE_REMOVED}. */
    private final List<Consumer<Boolean>> busWatchers = new CopyOnWriteArrayList<>();

    public boolean isActive(SimulatedFault fault) {
        return active.contains(fault);
    }

    public Set<SimulatedFault> active() {
        synchronized (active) {
            return EnumSet.copyOf(active.isEmpty() ? EnumSet.noneOf(SimulatedFault.class) : active);
        }
    }

    public void arm(SimulatedFault fault) {
        if (active.add(fault)) {
            if (fault == SimulatedFault.DRIVE_STALE_HANDLE) {
                driveGeneration.incrementAndGet();
            }
            logger.warn("SIMULATED FAULT ARMED: {} - {}", fault, fault.description());
            if (fault == SimulatedFault.DRIVE_REMOVED) {
                announceDriveBus(false);
            }
        }
    }

    public void clear(SimulatedFault fault) {
        if (active.remove(fault)) {
            logger.warn("SIMULATED FAULT CLEARED: {}", fault);
            if (fault == SimulatedFault.DRIVE_REMOVED) {
                announceDriveBus(true);
            }
        }
    }

    public void clearAll() {
        boolean driveReturns;
        synchronized (active) {
            driveReturns = active.contains(SimulatedFault.DRIVE_REMOVED);
            if (!active.isEmpty()) {
                logger.warn("SIMULATED FAULTS CLEARED: {}", active);
                active.clear();
            }
        }
        if (driveReturns) {
            announceDriveBus(true);
        }
    }

    /** True while {@link SimulatedFault#DRIVE_REMOVED} holds the drive off the bus. */
    boolean driveRemoved() {
        return isActive(SimulatedFault.DRIVE_REMOVED);
    }

    /**
     * Tells {@code watcher} whenever the drive leaves ({@code false}) or rejoins ({@code true}) the
     * bus, as the USB stack tells a driver; the returned action stops it. Called on the arming thread.
     */
    Runnable watchDriveBus(Consumer<Boolean> watcher) {
        busWatchers.add(watcher);
        return () -> busWatchers.remove(watcher);
    }

    private void announceDriveBus(boolean present) {
        for (Consumer<Boolean> watcher : busWatchers) {
            watcher.accept(present);
        }
    }

    /**
     * Disarms a one-shot fault as it fires; true if it was armed. Two callers race for it, and only
     * one gets it.
     */
    boolean consume(SimulatedFault fault) {
        if (active.remove(fault)) {
            logger.warn("SIMULATED FAULT FIRED: {} - {}", fault, fault.description());
            return true;
        }
        return false;
    }

    long driveGeneration() {
        return driveGeneration.get();
    }

    /** True when this handle predates the stale-handle fault and must therefore refuse. */
    boolean isStale(long handleGeneration) {
        return isActive(SimulatedFault.DRIVE_STALE_HANDLE) && handleGeneration < driveGeneration.get();
    }
}
