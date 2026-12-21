package ch.rupfizupfi.deck.testrunner;

import ch.rupfizupfi.deck.device.HardwareModeInfo;
import ch.rupfizupfi.deck.device.api.ControlSource;
import ch.rupfizupfi.deck.device.api.Drive;
import ch.rupfizupfi.deck.device.api.DriveDeadlineException;
import ch.rupfizupfi.deck.device.api.DriveLinkDownException;
import ch.rupfizupfi.deck.device.frequencyinverter.FrequencyInverterDevice;
import jakarta.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AbstractDependsOnBeanFactoryPostProcessor;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * On a real bench switches the motor off at boot, ahead of the database. A crash leaves the drive as
 * it was, row or no row, so every real-mode boot owes the de-energize. The one exception is a drive
 * that reports {@link ControlSource#REMOTE}: on this bench that is the push-button control board, so
 * an operator may be running it by hand and it is left alone (owner decision, OQ-87). LOCAL is the
 * deck's own USB control and is de-energized.
 * <p>
 * The constructor starts the de-energize, and {@link DataSourceWaitsForIt} makes the
 * {@link DataSource} depend on this bean, so the first connection, Flyway and the schema validation
 * all come after it: a slow, hung or unreachable database neither delays the de-energize nor, by
 * failing the boot, prevents it (BL-249). The drive does not stop by itself when the deck is gone
 * (OQ-85), so nothing else would.
 * <p>
 * The de-energize goes through the {@link FrequencyInverterDevice}'s own reference-counted handle,
 * never a private handle (H-13), and {@link BootDeEnergizeGate} holds every Start back until it is
 * done, so a run can neither share the bus with it nor be de-energized mid-setup.
 */
@Component(BootDeEnergizer.BEAN_NAME)
public class BootDeEnergizer {

    private static final Logger logger = LoggerFactory.getLogger(BootDeEnergizer.class);

    static final String BEAN_NAME = "bootDeEnergizer";

    /** False switches the boot de-energize off, for a real-mode context test that must touch no hardware. */
    public static final String DE_ENERGIZE_PROPERTY = "deck.startup.de-energize";

    static final String PURPOSE = "the boot de-energize of the drive (if this persists, the drive open"
            + " is wedged and the deck needs a restart)";

    /**
     * How long a failed boot holds the JVM's exit for a de-energize still in flight: the same bound
     * as the shutdown stop, {@link ShutdownSafeStop#STOP_BOUND_MS}.
     */
    static final long FAILED_BOOT_HOLD_MS = ShutdownSafeStop.STOP_BOUND_MS;

    /** The latest de-energize this process started, for {@link FailedBootHold}. */
    private static final AtomicReference<CountDownLatch> inFlight = new AtomicReference<>();

    private final Function<Drive, ControlSource> controlSourceProbe;

    /** Null unless this boot owes a de-energize; open again once it ran or could not. */
    private final @Nullable CountDownLatch token;

    @Autowired
    public BootDeEnergizer(ObjectProvider<FrequencyInverterDevice> frequencyInverter,
                           HardwareModeInfo hardwareModeInfo,
                           @Value("${" + DE_ENERGIZE_PROPERTY + ":true}") boolean deEnergizeEnabled) {
        this(frequencyInverter::getIfAvailable, hardwareModeInfo, deEnergizeEnabled, Drive::readControlSource);
    }

    BootDeEnergizer(Supplier<FrequencyInverterDevice> frequencyInverter,
                    HardwareModeInfo hardwareModeInfo,
                    boolean deEnergizeEnabled,
                    Function<Drive, ControlSource> controlSourceProbe) {
        this.controlSourceProbe = controlSourceProbe;
        if (!deEnergizeEnabled || hardwareModeInfo.isSimulated()) {
            logger.info("skipping the boot de-energize: {}", deEnergizeEnabled
                    ? "hardware mode is " + hardwareModeInfo.modeName()
                    : DE_ENERGIZE_PROPERTY + " is false");
            this.token = null;
            return;
        }
        // Before the web server exists, so no Start can slip ahead of the de-energize.
        CountDownLatch token = BootDeEnergizeGate.begin(PURPOSE);
        this.token = token;
        inFlight.set(token);
        boolean handedOff = false;
        try {
            FrequencyInverterDevice device = frequencyInverter.get();
            if (device == null) {
                logger.warn("no frequency inverter device is available, the drive cannot be"
                        + " de-energized at boot");
                return;
            }
            // Daemon: DriveProvider.open() can wedge uninterruptibly in native code with no drive
            // attached, and this keeps that out of readiness and JVM shutdown.
            Thread.ofPlatform()
                    .daemon()
                    .name("startup-drive-deenergize")
                    .start(() -> {
                        try {
                            deEnergize(device);
                        } finally {
                            BootDeEnergizeGate.complete(token);
                        }
                    });
            handedOff = true;
        } catch (Throwable t) {
            // Never thrown on: the DataSource depends on this bean, so a throw would fail the boot.
            logger.warn("could not start the boot de-energize", t);
        } finally {
            // A path that never reached the thread must not hold every Start back for good.
            if (!handedOff) {
                BootDeEnergizeGate.complete(token);
            }
        }
    }

    /**
     * For tests.
     *
     * @return true once this boot's de-energize is done or none was owed
     */
    boolean awaitDone(long timeoutMs) throws InterruptedException {
        return token == null || token.await(timeoutMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Not {@code MotorSafetyController.safeStop()}: on a fresh process {@code motorEnergized} is
     * false, so it would treat this as "nothing to stop", and its tier 2 tears down a USB handle.
     * <p>
     * Through the device's own reference, so a holder that already has the handle shares it rather
     * than a second session opening on the bus. Best effort: a bench that is switched off must
     * produce warnings, not a failed boot.
     */
    private void deEnergize(FrequencyInverterDevice device) {
        try {
            device.connect();
        } catch (DriveLinkDownException e) {
            // MotorSafetyController does not exist yet to latch on this DOWN, so say it here. The
            // device keeps the stop owed, and MotorSafetyController pays it once the link is back.
            logger.error("boot de-energize NOT sent: no drive on USB ({}). The drive does NOT stop by itself"
                    + " on a lost USB link - if the motor may be running, USE THE PHYSICAL E-STOP; a verified"
                    + " stop is sent once the link is back", e.getMessage());
            return;
        } catch (Throwable t) {
            logger.warn("could not open the drive for the boot de-energize", t);
            return;
        }

        try {
            device.withDrive(this::deEnergizeUnlessRemote);
        } catch (Throwable t) {
            logger.warn("boot de-energize failed", t);
        } finally {
            try {
                device.disconnect();
            } catch (Throwable t) {
                logger.warn("releasing the boot de-energize's drive reference failed", t);
            }
        }
    }

    /**
     * The probe is one read-only drive request ahead of the stop, bounded like it by the driver's own
     * deadline, so it adds one request's worth to how long {@link BootDeEnergizeGate} stays closed.
     * Only an affirmative {@link ControlSource#REMOTE} skips: an unknown source de-energizes, as every
     * boot did before the drive could report it.
     * <p>
     * {@link Drive#stop()}, as {@code MotorSafetyController#commandStop} sends it: start and general
     * enable cleared and the speed reference zero, never a ramp or a reversal. One telegram on a gated
     * driver; an older plugin runs the contract's two-call fallback, which this boot may send although
     * the deck refuses to energize through such a plugin - it is idempotent, and the poll only reads.
     */
    private void deEnergizeUnlessRemote(Drive drive) {
        ControlSource source;
        String unknownBecause;
        try {
            source = controlSourceProbe.apply(drive);
            unknownBecause = "the drive plugin answered UNKNOWN, as one built against device-api older"
                    + " than 1.3.0 always does";
        } catch (Throwable t) {
            logger.warn("could not read the drive's control source", t);
            source = ControlSource.UNKNOWN;
            unknownBecause = "reading it failed: " + t;
        }
        if (source == null) {
            source = ControlSource.UNKNOWN;
            unknownBecause = "the drive plugin answered null";
        }

        switch (source) {
            case REMOTE -> {
                logger.warn("boot de-energize SKIPPED: the drive is under REMOTE control (button control"
                        + " board), so it was left as is - an operator may be running it; no command was"
                        + " sent to the drive");
                return;
            }
            case LOCAL -> logger.info("de-energizing the drive at boot, it is under LOCAL (USB/deck) control");
            case UNKNOWN -> logger.warn("de-energizing the drive at boot although its control source is"
                    + " unknown - {}; a drive under the button board is not exempted", unknownBecause);
        }

        try {
            drive.stop();
        } catch (DriveDeadlineException e) {
            logger.warn("boot de-energize missed its deadline behind a transaction still in flight; the"
                    + " stop stays queued and goes out once that transaction ends: {}", e.getMessage());
        } catch (Throwable t) {
            logger.warn("the stop failed during the boot de-energize", t);
        }
    }

    /**
     * Makes every {@link DataSource} bean depend on {@link BootDeEnergizer}, Boot's own mechanism for
     * ordering Flyway ahead of JPA. A {@code BeanFactoryPostProcessor}, so it sees the definitions
     * before anything is instantiated.
     */
    @Component
    public static class DataSourceWaitsForIt extends AbstractDependsOnBeanFactoryPostProcessor {
        public DataSourceWaitsForIt() {
            super(DataSource.class, BEAN_NAME);
        }
    }

    /**
     * Holds a failed boot's exit for a de-energize still in flight: its thread is a daemon, so a boot
     * that fails fast - a refused connection, an unknown host - would otherwise end the JVM mid-stop.
     * Best effort: the failed refresh has already destroyed the singletons, and the boot still fails.
     * <p>
     * Registered on the {@code SpringApplication} in {@code Application#main}, because a context that
     * never refreshed has no listener beans to deliver the event to.
     */
    public static final class FailedBootHold implements ApplicationListener<ApplicationFailedEvent> {

        private final long boundMs;

        public FailedBootHold() {
            this(FAILED_BOOT_HOLD_MS);
        }

        FailedBootHold(long boundMs) {
            this.boundMs = boundMs;
        }

        @Override
        public void onApplicationEvent(ApplicationFailedEvent event) {
            hold();
        }

        /**
         * @return false if a de-energize was still in flight when the bound ran out
         */
        boolean hold() {
            CountDownLatch token = inFlight.get();
            if (token == null || token.getCount() == 0) {
                return true;
            }
            logger.warn("the boot failed while the drive de-energize is still running, holding the exit"
                    + " up to {} ms for it", boundMs);
            boolean done;
            try {
                done = token.await(boundMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                done = false;
            }
            if (!done) {
                logger.error("the boot failed and the drive de-energize did not finish within {} ms: the"
                        + " motor may still be energized - USE THE PHYSICAL E-STOP", boundMs);
            }
            return done;
        }
    }
}
