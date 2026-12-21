package ch.rupfizupfi.deck.messaging;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;
import org.springframework.web.socket.messaging.SessionSubscribeEvent;
import org.springframework.web.socket.messaging.SessionUnsubscribeEvent;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class StompTopicAudienceTest {

    private static final String FORCE_FEED = "/topic/load-cell";

    private final StompTopicAudience audience = new StompTopicAudience();

    @Test
    void anExistingSubscriptionSatisfiesTheWaitAtOnce() throws InterruptedException {
        audience.onApplicationEvent(subscribe("s1", "sub-0", FORCE_FEED));

        long startedAt = System.nanoTime();
        assertThat(audience.awaitSubscriber(FORCE_FEED, 5000)).isTrue();
        assertThat(elapsedMs(startedAt)).isLessThan(1000);
    }

    @Test
    void theWaitGivesUpOnceTheBoundRunsOut() throws InterruptedException {
        long startedAt = System.nanoTime();
        assertThat(audience.awaitSubscriber(FORCE_FEED, 200)).isFalse();
        assertThat(elapsedMs(startedAt)).isGreaterThanOrEqualTo(200);
    }

    @Test
    @Timeout(10)
    void aSubscriptionOnAnotherThreadWakesAPendingWait() throws InterruptedException {
        Thread.ofPlatform().start(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            audience.onApplicationEvent(subscribe("s1", "sub-0", FORCE_FEED));
        });

        long startedAt = System.nanoTime();
        assertThat(audience.awaitSubscriber(FORCE_FEED, 5000)).isTrue();
        assertThat(elapsedMs(startedAt)).isBetween(150L, 2000L);
    }

    @Test
    void anUnsubscribeTakesTheSubscriptionAway() throws InterruptedException {
        audience.onApplicationEvent(subscribe("s1", "sub-0", FORCE_FEED));
        audience.onApplicationEvent(unsubscribe("s1", "sub-0"));

        assertThat(audience.hasSubscriber(FORCE_FEED)).isFalse();
        assertThat(audience.awaitSubscriber(FORCE_FEED, 50)).isFalse();
    }

    @Test
    void aDisconnectDropsEverySubscriptionOfThatSessionOnly() {
        audience.onApplicationEvent(subscribe("s1", "sub-0", FORCE_FEED));
        audience.onApplicationEvent(subscribe("s1", "sub-1", "/topic/logs"));
        audience.onApplicationEvent(subscribe("s2", "sub-0", "/topic/logs"));

        audience.onApplicationEvent(disconnect("s1"));

        assertThat(audience.hasSubscriber(FORCE_FEED)).isFalse();
        assertThat(audience.hasSubscriber("/topic/logs")).isTrue();
    }

    @Test
    void aSubscriptionToAnotherTopicDoesNotCount() throws InterruptedException {
        audience.onApplicationEvent(subscribe("s1", "sub-0", "/topic/test-state"));

        assertThat(audience.awaitSubscriber(FORCE_FEED, 50)).isFalse();
    }

    private static long elapsedMs(long startedAtNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);
    }

    private static SessionSubscribeEvent subscribe(String sessionId, String subscriptionId, String destination) {
        StompHeaderAccessor headers = StompHeaderAccessor.create(StompCommand.SUBSCRIBE);
        headers.setDestination(destination);
        return new SessionSubscribeEvent(StompTopicAudienceTest.class, frame(headers, sessionId, subscriptionId));
    }

    private static SessionUnsubscribeEvent unsubscribe(String sessionId, String subscriptionId) {
        StompHeaderAccessor headers = StompHeaderAccessor.create(StompCommand.UNSUBSCRIBE);
        return new SessionUnsubscribeEvent(StompTopicAudienceTest.class, frame(headers, sessionId, subscriptionId));
    }

    private static SessionDisconnectEvent disconnect(String sessionId) {
        StompHeaderAccessor headers = StompHeaderAccessor.create(StompCommand.DISCONNECT);
        headers.setSessionId(sessionId);
        Message<byte[]> frame = MessageBuilder.createMessage(new byte[0], headers.getMessageHeaders());
        return new SessionDisconnectEvent(StompTopicAudienceTest.class, frame, sessionId, CloseStatus.NORMAL);
    }

    private static Message<byte[]> frame(StompHeaderAccessor headers, String sessionId, String subscriptionId) {
        headers.setSessionId(sessionId);
        headers.setSubscriptionId(subscriptionId);
        return MessageBuilder.createMessage(new byte[0], headers.getMessageHeaders());
    }
}
