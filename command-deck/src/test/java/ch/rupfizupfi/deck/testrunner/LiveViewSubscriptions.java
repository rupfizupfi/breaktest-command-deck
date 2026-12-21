package ch.rupfizupfi.deck.testrunner;

import ch.rupfizupfi.deck.messaging.StompTopicAudience;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.web.socket.messaging.SessionSubscribeEvent;

/** A browser's force-feed subscription, as Spring's STOMP handler would announce it. */
final class LiveViewSubscriptions {

    private LiveViewSubscriptions() {
    }

    static void subscribeToForceFeed(StompTopicAudience audience, String sessionId) {
        StompHeaderAccessor headers = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        headers.setSessionId(sessionId);
        headers.setSubscriptionId("sub-0");
        headers.setDestination(TestRunnerThread.FORCE_FEED);
        Message<byte[]> frame = MessageBuilder.createMessage(new byte[0], headers.getMessageHeaders());
        audience.onApplicationEvent(new SessionSubscribeEvent(LiveViewSubscriptions.class, frame));
    }
}
