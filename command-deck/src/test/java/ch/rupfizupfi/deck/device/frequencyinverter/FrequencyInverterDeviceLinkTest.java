package ch.rupfizupfi.deck.device.frequencyinverter;

import ch.rupfizupfi.deck.device.api.Drive;
import ch.rupfizupfi.deck.device.api.DriveLinkDownException;
import ch.rupfizupfi.deck.device.api.DriveLinkState;
import ch.rupfizupfi.deck.device.api.DriveLinkSubscription;
import ch.rupfizupfi.deck.device.simulated.SimulatedBench;
import ch.rupfizupfi.deck.device.simulated.SimulatedBenchProperties;
import ch.rupfizupfi.deck.device.simulated.SimulatedDriveProvider;
import ch.rupfizupfi.deck.device.simulated.SimulatedFault;
import ch.rupfizupfi.deck.device.simulated.SimulatedFaultSwitches;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The device's watch on its handle's link (contract 1.8.0): subscribed when a handle opens, closed
 * with it on every path that drops it, and reported to the deck's listeners across handles. Over
 * the simulated bench, whose {@link SimulatedFault#DRIVE_REMOVED} takes the drive off the bus.
 */
@Timeout(value = 20, unit = TimeUnit.SECONDS)
class FrequencyInverterDeviceLinkTest {

    private final SimulatedFaultSwitches faults = new SimulatedFaultSwitches();
    private final SimulatedDriveProvider provider =
            new SimulatedDriveProvider(new SimulatedBench(new SimulatedBenchProperties(), faults), faults);
    private final FrequencyInverterDevice device = new FrequencyInverterDevice(provider);
    private final List<DriveLinkState> seen = new CopyOnWriteArrayList<>();

    private void awaitSeen(DriveLinkState... states) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(seen).containsExactly(states));
    }

    @Test
    void aDriveLeavingAndRejoiningTheBusIsReportedDownThenUp() {
        device.connect();
        try {
            device.addLinkStateListener(seen::add);
            assertThat(device.linkState()).isEqualTo(DriveLinkState.UP);

            faults.arm(SimulatedFault.DRIVE_REMOVED);
            awaitSeen(DriveLinkState.DOWN);
            assertThat(device.linkState()).isEqualTo(DriveLinkState.DOWN);
            assertThatThrownBy(() -> device.withDrive(Drive::getMotorSpeedValueAsRpm))
                    .isInstanceOf(DriveLinkDownException.class);

            faults.clear(SimulatedFault.DRIVE_REMOVED);
            awaitSeen(DriveLinkState.DOWN, DriveLinkState.UP);
            assertThat(device.queryDrive(Drive::getMotorSpeedValueAsRpm)).isZero();
        } finally {
            device.disconnect();
        }
    }

    /** Tier 2 drops the handle: its link is no longer the device's, so a removal after it is not reported. */
    @Test
    void aDroppedHandlesLinkIsNoLongerReported() throws InterruptedException {
        device.connect();
        try {
            device.addLinkStateListener(seen::add);
            device.invalidateConnection();

            faults.arm(SimulatedFault.DRIVE_REMOVED);
            Thread.sleep(200);

            assertThat(seen).isEmpty();
            assertThat(device.linkState()).isEqualTo(DriveLinkState.UP);
        } finally {
            faults.clear(SimulatedFault.DRIVE_REMOVED);
            device.disconnect();
        }
    }

    /** An open that finds no drive reports DOWN; the handle opened once it is back reports UP. */
    @Test
    void anOpenThatFindsNoDriveReportsDownAndTheNextOpenUp() {
        device.addLinkStateListener(seen::add);
        faults.arm(SimulatedFault.DRIVE_REMOVED);

        assertThatThrownBy(device::connect).isInstanceOf(DriveLinkDownException.class);
        assertThat(device.linkState()).isEqualTo(DriveLinkState.DOWN);
        assertThat(device.isConnected()).isFalse();

        faults.clear(SimulatedFault.DRIVE_REMOVED);
        device.connect();
        try {
            assertThat(seen).containsExactly(DriveLinkState.DOWN, DriveLinkState.UP);
        } finally {
            device.disconnect();
        }
    }

    @Test
    void aClosedDeviceSubscriptionHearsNothingMore() {
        device.connect();
        try {
            DriveLinkSubscription subscription = device.addLinkStateListener(seen::add);
            subscription.close();
            subscription.close();

            faults.arm(SimulatedFault.DRIVE_REMOVED);
            await().atMost(Duration.ofSeconds(5)).until(() -> device.linkState() == DriveLinkState.DOWN);
            assertThat(seen).isEmpty();
        } finally {
            faults.clear(SimulatedFault.DRIVE_REMOVED);
            device.disconnect();
        }
    }

    /** The handle's own subscription is closed with it on disconnect and on the out-of-band close. */
    @Test
    void theHandlesSubscriptionIsClosedWithTheHandleOnEveryDropPath() {
        Drive first = mock(Drive.class);
        Drive second = mock(Drive.class);
        DriveLinkSubscription firstWatch = mock(DriveLinkSubscription.class);
        DriveLinkSubscription secondWatch = mock(DriveLinkSubscription.class);
        when(first.addLinkStateListener(any())).thenReturn(firstWatch);
        when(first.linkState()).thenReturn(DriveLinkState.UP);
        when(second.addLinkStateListener(any())).thenReturn(secondWatch);
        when(second.linkState()).thenReturn(DriveLinkState.UP);
        var handles = List.of(first, second).iterator();
        var mocked = new FrequencyInverterDevice(handles::next);

        mocked.connect();
        verify(first).addLinkStateListener(any());
        verify(firstWatch, never()).close();
        mocked.closeDriveHandle();
        verify(firstWatch).close();

        mocked.invalidateConnection();
        mocked.connect();
        verify(second).addLinkStateListener(any());
        mocked.disconnect();
        mocked.disconnect();
        verify(secondWatch).close();
    }
}
