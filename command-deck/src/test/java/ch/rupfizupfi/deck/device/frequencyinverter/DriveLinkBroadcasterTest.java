package ch.rupfizupfi.deck.device.frequencyinverter;

import ch.rupfizupfi.deck.data.SettingRepository;
import ch.rupfizupfi.deck.device.DeviceService;
import ch.rupfizupfi.deck.device.api.DriveLinkState;
import ch.rupfizupfi.deck.device.api.LoadCellStream;
import ch.rupfizupfi.deck.device.loadcell.SessionAwareStreamProvider;
import ch.rupfizupfi.deck.device.simulated.SimulatedBench;
import ch.rupfizupfi.deck.device.simulated.SimulatedBenchProperties;
import ch.rupfizupfi.deck.device.simulated.SimulatedDriveProvider;
import ch.rupfizupfi.deck.device.simulated.SimulatedFault;
import ch.rupfizupfi.deck.device.simulated.SimulatedFaultSwitches;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** {@code /topic/frequency-inverter-link}: one frame per change, and the state a late browser reads. */
class DriveLinkBroadcasterTest {

    private static final String TOPIC = "/topic/frequency-inverter-link";

    private final SimpMessagingTemplate template = mock(SimpMessagingTemplate.class);
    private final AtomicLong now = new AtomicLong(1000);
    private final DriveLinkBroadcaster broadcaster = new DriveLinkBroadcaster(template, now::get);
    // The payload parameter is Object; capture() and any() are cast to it so the overload binds.
    private final ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);

    @Test
    void itIsUnknownAndSilentUntilAHandleReports() {
        broadcaster.onChange(null);

        assertThat(broadcaster.current()).isEqualTo(DriveLinkStatus.UNKNOWN);
        verify(template, never()).convertAndSend(eq(TOPIC), (Object) any());
    }

    @Test
    void downThenUpPublishesEachChangeWithItsTime() {
        broadcaster.onChange(DriveLinkState.UP);
        now.set(2000);
        broadcaster.onChange(DriveLinkState.DOWN);
        now.set(3000);
        broadcaster.onChange(DriveLinkState.UP);

        verify(template, times(3)).convertAndSend(eq(TOPIC), (Object) sent.capture());
        assertThat(sent.getAllValues()).containsExactly(
                new DriveLinkStatus(DriveLinkStatus.State.UP, 1000L),
                new DriveLinkStatus(DriveLinkStatus.State.DOWN, 2000L),
                new DriveLinkStatus(DriveLinkStatus.State.UP, 3000L));
        assertThat(broadcaster.current()).isEqualTo(new DriveLinkStatus(DriveLinkStatus.State.UP, 3000L));
    }

    /** A repeat is no change: the outage's age keeps counting from the first DOWN. */
    @Test
    void aRepeatSendsNothingAndKeepsTheOriginalTime() {
        broadcaster.onChange(DriveLinkState.DOWN);
        now.set(5000);
        broadcaster.onChange(DriveLinkState.DOWN);

        verify(template, times(1)).convertAndSend(eq(TOPIC), (Object) any());
        assertThat(broadcaster.current()).isEqualTo(new DriveLinkStatus(DriveLinkStatus.State.DOWN, 1000L));
    }

    @Test
    void aFailedSendNeitherThrowsNorLosesTheState() {
        doThrow(new IllegalStateException("broker down")).when(template).convertAndSend(eq(TOPIC), (Object) any());

        broadcaster.onChange(DriveLinkState.DOWN);

        assertThat(broadcaster.current().state()).isEqualTo(DriveLinkStatus.State.DOWN);
    }

    /** Wired by DeviceService, over the simulator's DRIVE_REMOVED: no dashboard poll involved. */
    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void deviceServicePublishesALinkLossFromAnyHandle() {
        var faults = new SimulatedFaultSwitches();
        var provider = new SimulatedDriveProvider(new SimulatedBench(new SimulatedBenchProperties(), faults), faults);
        @SuppressWarnings("unchecked")
        ObjectProvider<SessionAwareStreamProvider> noSessionAware = mock(ObjectProvider.class);
        var service = new DeviceService(template, mock(SettingRepository.class), new FrequencyInverterDevice(provider),
                () -> mock(LoadCellStream.class), noSessionAware);
        assertThat(service.driveLinkStatus()).isEqualTo(DriveLinkStatus.UNKNOWN);

        var inverter = service.getFrequencyInverter();
        inverter.connect(); // as a run does, without the dashboard's hold
        try {
            assertThat(service.driveLinkStatus().state()).isEqualTo(DriveLinkStatus.State.UP);

            faults.arm(SimulatedFault.DRIVE_REMOVED);
            await().atMost(Duration.ofSeconds(5)).until(
                    () -> service.driveLinkStatus().state() == DriveLinkStatus.State.DOWN);

            faults.clear(SimulatedFault.DRIVE_REMOVED);
            await().atMost(Duration.ofSeconds(5)).until(
                    () -> service.driveLinkStatus().state() == DriveLinkStatus.State.UP);
        } finally {
            faults.clear(SimulatedFault.DRIVE_REMOVED);
            inverter.disconnect();
        }

        verify(template, times(3)).convertAndSend(eq(TOPIC), (Object) sent.capture());
        assertThat(sent.getAllValues()).extracting(status -> ((DriveLinkStatus) status).state())
                .containsExactly(DriveLinkStatus.State.UP, DriveLinkStatus.State.DOWN, DriveLinkStatus.State.UP);
    }
}
