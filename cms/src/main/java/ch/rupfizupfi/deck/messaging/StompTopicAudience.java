package ch.rupfizupfi.deck.messaging;

import org.springframework.context.ApplicationListener;
import org.springframework.messaging.simp.SimpMessageHeaderAccessor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.AbstractSubProtocolEvent;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;
import org.springframework.web.socket.messaging.SessionSubscribeEvent;
import org.springframework.web.socket.messaging.SessionUnsubscribeEvent;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Which topics a STOMP client is subscribed to, so the server can wait for a live view before it
 * sends the first frame of something. The simple broker answers a SUBSCRIBE with no RECEIPT, so a
 * client cannot confirm its own subscription; Spring's subscribe event is the only signal there is.
 * It fires once the frame is handed to the broker, i.e. "subscribed", not "delivered to".
 */
@Component
public class StompTopicAudience implements ApplicationListener<AbstractSubProtocolEvent> {

    /** Session id to its subscriptions, subscription id to destination. Guarded by {@code this}. */
    private final Map<String, Map<String, String>> subscriptions = new HashMap<>();

    @Override
    public synchronized void onApplicationEvent(AbstractSubProtocolEvent event) {
        SimpMessageHeaderAccessor headers = SimpMessageHeaderAccessor.wrap(event.getMessage());
        switch (event) {
            case SessionSubscribeEvent _ -> {
                String sessionId = headers.getSessionId();
                String subscriptionId = headers.getSubscriptionId();
                String destination = headers.getDestination();
                if (sessionId != null && subscriptionId != null && destination != null) {
                    subscriptions.computeIfAbsent(sessionId, id -> new HashMap<>()).put(subscriptionId, destination);
                    notifyAll();
                }
            }
            case SessionUnsubscribeEvent _ -> {
                Map<String, String> session = subscriptions.get(headers.getSessionId());
                if (session != null) {
                    session.remove(headers.getSubscriptionId());
                    if (session.isEmpty()) {
                        subscriptions.remove(headers.getSessionId());
                    }
                }
            }
            case SessionDisconnectEvent disconnect -> subscriptions.remove(disconnect.getSessionId());
            default -> {
            }
        }
    }

    public synchronized boolean hasSubscriber(String destination) {
        return subscriptions.values().stream().anyMatch(session -> session.containsValue(destination));
    }

    /**
     * Waits until some session is subscribed to {@code destination}, at most {@code timeoutMs}.
     *
     * @return false when the bound ran out with nobody subscribed
     */
    public synchronized boolean awaitSubscriber(String destination, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!hasSubscriber(destination)) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return true;
    }
}
