package ch.rupfizupfi.deck.testrunner;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import ch.rupfizupfi.deck.device.HardwareModeInfo;
import ch.rupfizupfi.deck.device.api.ControlSource;
import ch.rupfizupfi.deck.device.api.Drive;
import ch.rupfizupfi.deck.device.api.DriveDeadlineException;
import ch.rupfizupfi.deck.device.api.DriveGating;
import ch.rupfizupfi.deck.device.api.DriveLinkDownException;
import ch.rupfizupfi.deck.device.api.DriveLane;
import ch.rupfizupfi.deck.device.api.DriveProvider;
import ch.rupfizupfi.deck.device.frequencyinverter.FrequencyInverterDevice;
import ch.rupfizupfi.deck.device.simulated.SimulatedBench;
import ch.rupfizupfi.deck.device.simulated.SimulatedBenchProperties;
import ch.rupfizupfi.deck.device.simulated.SimulatedDriveProvider;
import ch.rupfizupfi.deck.device.simulated.SimulatedFaultSwitches;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The boot de-energize. It runs on a detached daemon thread ("startup-drive-deenergize") that the
 * constructor starts, because a drive open can wedge forever, so the tests synchronize on the
 * de-energizer's own token with a bounded await. The device is a real {@link FrequencyInverterDevice},
 * so its reference count and monitor are the production ones.
 */
class BootDeEnergizerTest {

    private final DriveProvider driveProvider = mock(DriveProvider.class);
    private final Drive drive = mock(Drive.class);
    private final FrequencyInverterDevice device = new FrequencyInverterDevice(driveProvider);
    private final ListAppender<ILoggingEvent> log = new ListAppender<>();
    private final Logger deEnergizerLogger = (Logger) LoggerFactory.getLogger(BootDeEnergizer.class);

    BootDeEnergizerTest() {
        when(driveProvider.open()).thenReturn(drive);
    }

    @BeforeEach
    void captureTheLog() {
        log.start();
        deEnergizerLogger.addAppender(log);
    }

    @AfterEach
    void leaveTheGateOpen() {
        deEnergizerLogger.detachAppender(log);
        // Process-wide: a test that left it closed would hold back the starts of TestRunnerThreadTest.
        BootDeEnergizeGate.resetForTests();
    }

    private BootDeEnergizer deEnergizer(String hardwareMode) {
        return deEnergizer(hardwareMode, ControlSource.UNKNOWN);
    }

    private BootDeEnergizer deEnergizer(String hardwareMode, ControlSource place) {
        return new BootDeEnergizer(() -> device, new HardwareModeInfo(hardwareMode), true, d -> place);
    }

    /** The Spring constructor, so the probe is the production one: {@link Drive#readControlSource}. */
    private static BootDeEnergizer wired(FrequencyInverterDevice wiredDevice) {
        @SuppressWarnings("unchecked")
        ObjectProvider<FrequencyInverterDevice> devices = mock(ObjectProvider.class);
        when(devices.getIfAvailable()).thenReturn(wiredDevice);
        return new BootDeEnergizer(devices, new HardwareModeInfo("real"), true);
    }

    private static void awaitDone(BootDeEnergizer deEnergizer) throws InterruptedException {
        assertThat(deEnergizer.awaitDone(5000))
                .as("the startup-drive-deenergize thread finished")
                .isTrue();
    }

    @Test
    void aRealBootDeEnergizesAtConstruction() throws Exception {
        // No ApplicationReadyEvent: the de-energize starts ahead of the database, not after it.
        awaitDone(deEnergizer("real"));

        verify(drive).stop();
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    @Test
    void simulatedModeNeverTouchesTheDrive() throws Exception {
        BootDeEnergizer deEnergizer = deEnergizer("simulated");

        assertThat(deEnergizer.awaitDone(0)).isTrue();
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
        verifyNoInteractions(driveProvider);
    }

    @Test
    void theDisablingPropertyKeepsARealBootOffTheHardware() throws Exception {
        // What DriverPluginBootTest relies on to boot real mode without touching a drive.
        BootDeEnergizer deEnergizer = new BootDeEnergizer(() -> device, new HardwareModeInfo("real"), false,
                d -> ControlSource.LOCAL);

        assertThat(deEnergizer.awaitDone(0)).isTrue();
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
        verify(drive, after(200).never()).stop();
        verifyNoInteractions(driveProvider);
    }

    @Test
    void missingDeviceWarnsAndOpensTheGateInsteadOfThrowing() {
        assertThatCode(() -> new BootDeEnergizer(() -> null, new HardwareModeInfo("real"), true,
                d -> ControlSource.LOCAL)).doesNotThrowAnyException();

        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    @Test
    void aDeviceThatCannotBeBuiltOpensTheGateInsteadOfFailingTheBoot() {
        // The DataSource depends on this bean, so a throw here would fail the boot.
        assertThatCode(() -> new BootDeEnergizer(() -> {
            throw new IllegalStateException("no DriveProvider bean");
        }, new HardwareModeInfo("real"), true, d -> ControlSource.LOCAL)).doesNotThrowAnyException();

        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    @Test
    void deEnergizeIsOneStopCallThenReleasesTheHandle() throws Exception {
        awaitDone(deEnergizer("real", ControlSource.LOCAL));

        // Drive#stop(), as the safe stop sends it: start and general enable cleared and the speed
        // reference zero in one telegram on a gated driver, so the motor coasts and never reverses.
        InOrder order = inOrder(drive);
        order.verify(drive).stop();
        order.verify(drive).close();
        verify(drive, never()).setGeneralEnable(anyBoolean());
        verify(drive, never()).setSpeedReferenceValueAsRpm(anyInt());
        verify(drive, never()).setStart(anyBoolean());
        assertThat(device.isDriveHandleOpen()).isFalse();
    }

    /**
     * BL-121: a plugin built before device-api 1.5.0 answers CALLER_SERIALIZES and has no stop() of
     * its own. The deck refuses to energize through it, but the boot still de-energizes it with the
     * contract's two-call fallback stop.
     */
    @Test
    void anUngatedPluginIsStillDeEnergizedAtBoot() throws Exception {
        when(drive.gating()).thenCallRealMethod();
        doCallRealMethod().when(drive).stop();
        assertThat(drive.gating()).isEqualTo(DriveGating.CALLER_SERIALIZES);

        awaitDone(deEnergizer("real", ControlSource.LOCAL));

        InOrder order = inOrder(drive);
        order.verify(drive).setControlParameters(false, false, null, null, null);
        order.verify(drive).setSpeedReferenceValueAsRpm(0);
        order.verify(drive).close();
    }

    @Test
    void aDriveUnderRemoteControlIsLeftAlone() throws Exception {
        // REMOTE is the button control board: an operator may be running it, so not one write may
        // reach the drive.
        awaitDone(deEnergizer("real", ControlSource.REMOTE));

        verify(drive, never()).stop();
        verify(drive, never()).setGeneralEnable(anyBoolean());
        verify(drive, never()).setSpeedReferenceValueAsRpm(anyInt());
        verify(drive, never()).setStart(anyBoolean());
        verify(drive, never()).setControlParameters(any(), any(), any(), any(), any());
        assertThat(device.isDriveHandleOpen()).isFalse();
    }

    @Test
    void theWiredProbeAsksTheDriveAndSkipsWhenItReportsRemote() throws Exception {
        when(drive.readControlSource()).thenReturn(ControlSource.REMOTE);

        awaitDone(wired(device));

        verify(drive).readControlSource();
        verify(drive, never()).stop();
        verify(drive, never()).setGeneralEnable(anyBoolean());
        verify(drive, never()).setSpeedReferenceValueAsRpm(anyInt());
        verify(drive, never()).setStart(anyBoolean());
        verify(drive).close();
    }

    @Test
    void theWiredProbeDeEnergizesWhenItReportsLocal() throws Exception {
        // LOCAL is the deck's own USB control: the boot owes it the stop.
        when(drive.readControlSource()).thenReturn(ControlSource.LOCAL);

        awaitDone(wired(device));

        InOrder order = inOrder(drive);
        order.verify(drive).readControlSource();
        order.verify(drive).stop();
        order.verify(drive).close();
    }

    @Test
    void aPluginOlderThanTheControlSourceQueryStillDeEnergizes() throws Exception {
        // Built against device-api < 1.3.0: the contract's default answers UNKNOWN.
        when(drive.readControlSource()).thenCallRealMethod();

        awaitDone(wired(device));

        verify(drive).stop();
    }

    @Test
    void aFailedControlSourceReadStillDeEnergizes() throws Exception {
        when(drive.readControlSource()).thenThrow(new RuntimeException("Timeout"));

        awaitDone(wired(device));

        verify(drive).stop();
    }

    @ParameterizedTest
    @NullSource
    @EnumSource(value = ControlSource.class, names = {"LOCAL", "UNKNOWN"})
    void everyAnswerButRemoteDeEnergizes(ControlSource source) throws Exception {
        awaitDone(deEnergizer("real", source));

        verify(drive).stop();
    }

    /** End to end over the simulated drive, whose control source the bench holds. */
    @ParameterizedTest
    @EnumSource(ControlSource.class)
    void theSimulatedDriveIsDeEnergizedUnlessItReportsRemote(ControlSource source) throws Exception {
        // Never started, so no plant tick thread runs and nothing needs stopping.
        SimulatedFaultSwitches faults = new SimulatedFaultSwitches();
        SimulatedBench bench = new SimulatedBench(new SimulatedBenchProperties(), faults);
        SimulatedDriveProvider provider = new SimulatedDriveProvider(bench, faults);
        Drive operator = provider.open();
        operator.setGeneralEnable(true);
        operator.setStart(true);
        bench.setControlSource(source);

        awaitDone(wired(new FrequencyInverterDevice(provider)));

        Map<String, Boolean> control = provider.open().getControlParameters();
        boolean leftAlone = source == ControlSource.REMOTE;
        assertThat(control.get("generalEnable")).isEqualTo(leftAlone);
        assertThat(control.get("start")).isEqualTo(leftAlone);
    }

    @Test
    void aThrowingStopStillReachesTheRelease() throws Exception {
        // Best-effort de-energize: a switched-off bench errors the stop, and the handle release
        // still runs.
        doThrow(new RuntimeException("no comms")).when(drive).stop();
        doThrow(new RuntimeException("close failed too")).when(drive).close();

        awaitDone(deEnergizer("real"));

        verify(drive).stop();
        verify(drive).close();
        assertThat(device.isDriveHandleOpen()).isFalse();
    }

    @Test
    void aStopThatMissesItsDeadlineIsLoggedAndTheHandleReleased() throws Exception {
        // A gated driver still sends a STOP that missed its deadline once the transaction ahead ends.
        doThrow(new DriveDeadlineException(DriveLane.STOP, "stop not answered within 1500 ms"))
                .when(drive).stop();

        awaitDone(deEnergizer("real"));

        verify(drive).stop();
        verify(drive).close();
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    @Test
    void aFailingOpenOpensTheGateWithoutThrowing() throws Exception {
        when(driveProvider.open()).thenThrow(new IllegalStateException("bench switched off"));

        awaitDone(deEnergizer("real"));

        verifyNoInteractions(drive);
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    @Test
    void noDriveOnUsbCallsForTheEStopAndLeavesTheStopOwed() throws Exception {
        // MotorSafetyController is not built yet at boot, so its latch and ERROR never see this DOWN.
        when(driveProvider.open()).thenThrow(new DriveLinkDownException("no drive on USB"));

        awaitDone(deEnergizer("real"));

        assertThat(log.list.stream().filter(event -> event.getLevel() == Level.ERROR))
                .singleElement()
                .satisfies(event -> assertThat(event.getFormattedMessage())
                        .contains("boot de-energize NOT sent", "USE THE PHYSICAL E-STOP"));
        assertThat(device.isLinkLossStopOwed())
                .as("the device keeps the stop owed for MotorSafetyController to pay once the link is back")
                .isTrue();
        verifyNoInteractions(drive);
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    @Test
    void anAlreadyOpenHandleIsSharedNeverASecondSession() throws Exception {
        // H-13: a private handle put a second USB session on the drive. A holder that opened the
        // device first must see its handle reused and left open.
        device.connect();

        awaitDone(deEnergizer("real"));

        verify(driveProvider, times(1)).open();
        verify(drive).stop();
        verify(drive, never()).close();
        assertThat(device.isDriveHandleOpen()).isTrue();
        device.disconnect();
    }

    @Test
    void theDeEnergizeWaitsForATierTwoSessionToEnd() throws Exception {
        // Its connect() takes the device's monitor, which a safe stop's tier 2 holds across its fresh
        // session, so the boot never opens or shares a handle beside that session (OQ-50).
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> device.runExclusive(() -> {
            holding.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();

        BootDeEnergizer deEnergizer = deEnergizer("real");

        verify(drive, after(300).never()).stop();
        verifyNoInteractions(driveProvider);
        release.countDown();
        holder.join(5000);
        awaitDone(deEnergizer);
        verify(drive).stop();
    }

    @Test
    void theGateHoldsStartsFromConstructionUntilTheDeEnergizeIsDone() throws Exception {
        CountDownLatch inDeEnergize = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            inDeEnergize.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(drive).stop();

        BootDeEnergizer deEnergizer = deEnergizer("real");
        assertThat(inDeEnergize.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(BootDeEnergizeGate.isPending()).isTrue();
        assertThat(BootDeEnergizeGate.pendingPurposes()).isEqualTo(BootDeEnergizer.PURPOSE);

        release.countDown();
        awaitDone(deEnergizer);
        assertThat(BootDeEnergizeGate.isPending()).isFalse();
    }

    // ---- ordering against the database --------------------------------------------------------

    /** A database that is down: the first DataSource touch, Hikari's first connect, is refused. */
    @Configuration(proxyBeanMethods = false)
    static class DatabaseDown {
        static final AtomicBoolean deEnergizeBegunFirst = new AtomicBoolean();

        @Bean
        DataSource dataSource() {
            deEnergizeBegunFirst.set(Bench.deEnergizerBuilt.get());
            throw new IllegalStateException("Connection to the database refused");
        }
    }

    /** Registered after DatabaseDown, so the de-energizer's definition comes after the DataSource's. */
    @Configuration(proxyBeanMethods = false)
    static class Bench {
        static FrequencyInverterDevice device;
        /** Set once the de-energizer's constructor, which starts the de-energize, has returned. */
        static final AtomicBoolean deEnergizerBuilt = new AtomicBoolean();

        @Bean
        HardwareModeInfo hardwareModeInfo() {
            return new HardwareModeInfo("real");
        }

        @Bean
        FrequencyInverterDevice frequencyInverterDevice() {
            return device;
        }

        @Bean(BootDeEnergizer.BEAN_NAME)
        BootDeEnergizer bootDeEnergizer(ObjectProvider<FrequencyInverterDevice> devices, HardwareModeInfo mode) {
            BootDeEnergizer deEnergizer = new BootDeEnergizer(devices, mode, true);
            deEnergizerBuilt.set(true);
            return deEnergizer;
        }
    }

    /**
     * BL-249: a boot whose database is unreachable fails before ApplicationReadyEvent, and the drive
     * is de-energized all the same. The DataSource is defined first, so without
     * {@link BootDeEnergizer.DataSourceWaitsForIt} it would fail the refresh before the de-energizer
     * was ever built. The stop takes 500 ms and the refresh fails at once, so {@code run()} returns
     * after the stop only because {@link BootDeEnergizer.FailedBootHold} held it on
     * {@code ApplicationFailedEvent}, as {@code Application#main} registers it.
     */
    @Test
    @Timeout(20)
    void aBootWithTheDatabaseDownStillDeEnergizesTheDrive() {
        AtomicBoolean stopped = new AtomicBoolean();
        doAnswer(invocation -> {
            Thread.sleep(500);
            stopped.set(true);
            return null;
        }).when(drive).stop();
        Bench.device = device;
        Bench.deEnergizerBuilt.set(false);
        DatabaseDown.deEnergizeBegunFirst.set(false);

        SpringApplication application = new SpringApplication(
                DatabaseDown.class, Bench.class, BootDeEnergizer.DataSourceWaitsForIt.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        application.setRegisterShutdownHook(false);
        // Only the hold: Boot's own listeners would re-initialise logging and read the config files.
        application.setListeners(List.of(new BootDeEnergizer.FailedBootHold(5000)));

        assertThatThrownBy(application::run).hasMessageContaining("Connection to the database refused");

        assertThat(stopped).as("the failed boot returned only after the stop had landed").isTrue();
        assertThat(DatabaseDown.deEnergizeBegunFirst)
                .as("the de-energize had begun before the DataSource was touched")
                .isTrue();
        verify(drive).stop();
    }

    @Test
    void theDataSourceDependsOnTheDeEnergizer() {
        new ApplicationContextRunner()
                .withUserConfiguration(BootDeEnergizer.DataSourceWaitsForIt.class, WorkingDatabase.class)
                .run(context -> assertThat(context.getBeanFactory().getBeanDefinition("dataSource").getDependsOn())
                        .contains(BootDeEnergizer.BEAN_NAME));
    }

    @Configuration(proxyBeanMethods = false)
    static class WorkingDatabase {
        @Bean
        BootDeEnergizer bootDeEnergizer() {
            return new BootDeEnergizer(() -> null, new HardwareModeInfo("simulated"), true, d -> ControlSource.LOCAL);
        }

        @Bean
        DataSource dataSource() {
            return mock(DataSource.class);
        }
    }

    // ---- a failed boot -------------------------------------------------------------------------

    @Test
    void aFailedBootWaitsForTheDeEnergizeInFlight() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(drive).stop();
        BootDeEnergizer deEnergizer = deEnergizer("real");
        Thread.ofPlatform().start(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            release.countDown();
        });

        assertThat(new BootDeEnergizer.FailedBootHold(5000).hold()).isTrue();

        assertThat(deEnergizer.awaitDone(0)).as("held until the de-energize was done").isTrue();
        verify(drive).stop();
    }

    @Test
    void aFailedBootStopsWaitingAtTheBoundAndCallsForTheEStop() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(drive).stop();
        BootDeEnergizer deEnergizer = deEnergizer("real");
        try {
            assertThat(new BootDeEnergizer.FailedBootHold(100).hold()).isFalse();

            assertThat(log.list.stream().filter(event -> event.getLevel() == Level.ERROR))
                    .singleElement()
                    .satisfies(event -> assertThat(event.getFormattedMessage()).contains("USE THE PHYSICAL E-STOP"));
        } finally {
            release.countDown();
            awaitDone(deEnergizer);
        }
    }

    @Test
    void aFailedBootWithNothingInFlightExitsAtOnce() {
        deEnergizer("simulated");

        long started = System.nanoTime();
        assertThat(new BootDeEnergizer.FailedBootHold(5000).hold()).isTrue();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1000);
    }
}
