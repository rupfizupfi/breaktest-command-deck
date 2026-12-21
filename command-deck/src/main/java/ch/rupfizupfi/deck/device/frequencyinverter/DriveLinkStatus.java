package ch.rupfizupfi.deck.device.frequencyinverter;

import jakarta.annotation.Nullable;

/**
 * The drive's USB link as broadcast on {@code /topic/frequency-inverter-link} and answered by
 * {@code DeviceInfoService#driveLink()}: what a handle last reported, which outlives that handle.
 *
 * @param state       {@link State#UNKNOWN} until a handle has reported a link state
 * @param sinceMillis server wall clock ({@code System.currentTimeMillis()}) of the change to
 *                    {@code state}, so the browser can show an age; null while {@code UNKNOWN}
 */
public record DriveLinkStatus(State state, @Nullable Long sinceMillis) {

    public static final DriveLinkStatus UNKNOWN = new DriveLinkStatus(State.UNKNOWN, null);

    /** {@code DriveLinkState} plus the one value the device-api enum has no need for. */
    public enum State {
        UP,
        /** The drive left the USB bus; the driver is reconnecting by itself. */
        DOWN,
        /** No drive handle has reported a link state since the deck started. */
        UNKNOWN
    }
}
