package ch.rupfizupfi.deck.device.api;

/**
 * A request that could not reach the drive because the handle's connection is gone
 * ({@link DriveLinkState#DOWN}): thrown at once, without waiting for a reply that cannot come, and
 * by a provider's {@code open()} that finds no drive to connect to. Since contract 1.8.0.
 * <p>
 * A {@link DriveCommunicationException}, so a caller that handles every comms failure alike keeps
 * working. One that tells them apart reads it as "the drive is unreachable, not slow": a timeout
 * may still have reached the drive, this never did - with one exception a provider documents, a
 * stop it holds for delivery once the link is back.
 */
public class DriveLinkDownException extends DriveCommunicationException {

    public DriveLinkDownException(String message, Throwable cause) {
        super(message, cause);
    }

    public DriveLinkDownException(String message) {
        super(message);
    }
}
