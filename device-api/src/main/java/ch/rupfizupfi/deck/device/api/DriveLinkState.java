package ch.rupfizupfi.deck.device.api;

/**
 * Whether a {@link Drive} handle has a working connection to its drive, as
 * {@link Drive#linkState()} answers it and {@link Drive#addLinkStateListener} reports it. Since
 * contract 1.8.0.
 * <p>
 * Not a measure of link quality: a timeout, a lost frame or a late reply leaves the link
 * {@link #UP}. {@link #DOWN} means the transport itself is gone - for the CFW11 over USB, the
 * device left the bus - so nothing sent on this handle can reach the drive until the provider has
 * reconnected by itself.
 */
public enum DriveLinkState {

    /** Requests go out on a connection the provider opened and verified. */
    UP,

    /**
     * The connection is gone and the provider is reconnecting by itself. Every call but a stop
     * fails at once with {@link DriveLinkDownException}; what a stop does is the provider's to
     * document ({@link Drive#addLinkStateListener}). Whatever the drive is doing, nothing on this
     * handle can stop it until the link is {@link #UP} again.
     */
    DOWN
}
