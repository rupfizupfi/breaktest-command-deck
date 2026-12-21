package ch.rupfizupfi.deck.device.simulated;

import ch.rupfizupfi.deck.device.api.Drive;
import ch.rupfizupfi.deck.device.api.DriveLinkDownException;
import ch.rupfizupfi.deck.device.api.DriveProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Registered only in simulated mode. The vendor auto-configurations match {@code real} and treat an
 * absent {@code deck.hardware.mode} as {@code real}, so the two sets accept disjoint values and can
 * never both be present, and an unset property resolves to hardware
 * ({@link ch.rupfizupfi.deck.device.HardwareMode#DEFAULT}) rather than to a simulator.
 */
@Component
@ConditionalOnProperty(name = "deck.hardware.mode", havingValue = "simulated")
public class SimulatedDriveProvider implements DriveProvider {

    private final SimulatedBench bench;
    private final SimulatedFaultSwitches faults;

    public SimulatedDriveProvider(SimulatedBench bench, SimulatedFaultSwitches faults) {
        this.bench = bench;
        this.faults = faults;
    }

    /**
     * A distinct handle every time onto the one shared plant, which tier 2 depends on.
     *
     * @throws DriveLinkDownException while {@link SimulatedFault#DRIVE_REMOVED} holds the drive off
     *                                the bus, as the contract asks of an open that finds no drive
     */
    @Override
    public Drive open() {
        if (faults.driveRemoved()) {
            throw new DriveLinkDownException("simulated drive is not on USB (injected fault)");
        }
        return new SimulatedDrive(bench, faults);
    }
}
