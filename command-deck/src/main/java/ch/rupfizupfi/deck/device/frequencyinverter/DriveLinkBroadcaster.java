package ch.rupfizupfi.deck.device.frequencyinverter;

import ch.rupfizupfi.deck.device.api.DriveLinkState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import java.util.function.LongSupplier;

/**
 * Pushes every change of the drive's USB link to {@value #TOPIC} and keeps the current
 * {@link DriveLinkStatus} for a browser that connects later ({@code DeviceInfoService#driveLink()}).
 * <p>
 * Its own topic rather than a field of {@link Info}: an Info frame exists only when a poll
 * succeeds, so a DOWN would never reach the browser that way. Fed by
 * {@link FrequencyInverterDevice#addLinkStateListener}, so it reports whoever holds the handle - the
 * dashboard's poll or a run.
 */
public class DriveLinkBroadcaster {
    private static final Logger logger = LoggerFactory.getLogger(DriveLinkBroadcaster.class);

    static final String TOPIC = "/topic/frequency-inverter-link";

    private final SimpMessagingTemplate template;
    private final LongSupplier clock;
    private volatile DriveLinkStatus current = DriveLinkStatus.UNKNOWN;

    public DriveLinkBroadcaster(SimpMessagingTemplate template) {
        this(template, System::currentTimeMillis);
    }

    DriveLinkBroadcaster(SimpMessagingTemplate template, LongSupplier clock) {
        this.template = template;
        this.clock = clock;
    }

    /**
     * A reported link state. A repeat keeps its original timestamp and sends nothing. Never throws:
     * it runs on the device's link fan-out, beside the run's reaction to the same DOWN.
     */
    public void onChange(DriveLinkState state) {
        if (state == null) {
            return;
        }
        var mapped = state == DriveLinkState.UP ? DriveLinkStatus.State.UP : DriveLinkStatus.State.DOWN;
        DriveLinkStatus next;
        synchronized (this) {
            if (current.state() == mapped) {
                return;
            }
            next = new DriveLinkStatus(mapped, clock.getAsLong());
            current = next;
        }
        try {
            template.convertAndSend(TOPIC, next);
        } catch (RuntimeException e) {
            logger.warn("Could not broadcast the drive link state {}", next.state(), e);
        }
    }

    public DriveLinkStatus current() {
        return current;
    }
}
