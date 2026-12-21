package ch.rupfizupfi.deck.device.api;

/**
 * A listener registered with {@link Drive#addLinkStateListener}; {@link #close()} removes it.
 * Since contract 1.8.0.
 */
@FunctionalInterface
public interface DriveLinkSubscription extends AutoCloseable {

    /**
     * Removes the listener; idempotent. A notification already being delivered may still arrive
     * once after this returns.
     */
    @Override
    void close();
}
