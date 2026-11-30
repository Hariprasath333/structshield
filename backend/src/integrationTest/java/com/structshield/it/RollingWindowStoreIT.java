package com.structshield.it;

import com.structshield.detection.RollingWindowStore;
import com.structshield.domain.TransactionStatus;
import com.structshield.ingestion.TransactionEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the Lua-based {@link RollingWindowStore#addAndGetWindow} against a real Redis 7.2
 * (Testcontainers, or localhost:6379 with -Dit.mode=local). No Spring context.
 */
class RollingWindowStoreIT {

    private static final boolean LOCAL = "local".equalsIgnoreCase(System.getProperty("it.mode"));
    private static final Duration WINDOW = Duration.ofMinutes(5);
    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");

    private static GenericContainer<?> redis;
    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate template;

    private RollingWindowStore store;
    private String merchant;
    private String payer;

    @BeforeAll
    static void startRedis() {
        String host = "localhost";
        int port = 6379;
        if (!LOCAL) {
            redis = new GenericContainer<>(DockerImageName.parse("redis:7.2-alpine")).withExposedPorts(6379);
            redis.start();
            host = redis.getHost();
            port = redis.getMappedPort(6379);
        }
        connectionFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(host, port));
        connectionFactory.afterPropertiesSet();
        connectionFactory.start();
        template = new StringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void stopRedis() {
        connectionFactory.destroy();
        if (redis != null) {
            redis.stop();
        }
    }

    @BeforeEach
    void setUp() {
        store = new RollingWindowStore(template);
        String id = UUID.randomUUID().toString().substring(0, 8);
        merchant = "m-" + id + "@okbank";
        payer = "p-" + id + "@okbank";
    }

    @Test
    void returnsEventsInsideTheWindowInTimeOrder() {
        TransactionEvent a = event("1900.00", T0);
        TransactionEvent b = event("1900.00", T0.plusSeconds(10));
        TransactionEvent c = event("600.00", T0.plusSeconds(20));

        assertThat(amounts(add(a))).containsExactly("1900.00");
        assertThat(amounts(add(b))).containsExactly("1900.00", "1900.00");
        List<TransactionEvent> window = add(c);

        assertThat(window).extracting(TransactionEvent::transactionId)
                .containsExactly(a.transactionId(), b.transactionId(), c.transactionId());
        assertThat(window.get(2)).isEqualTo(c); // full round trip through JSON, Instant included
    }

    @Test
    void expiresEntriesAtOrBeforeTheWindowStartAndSetsTheTtl() {
        TransactionEvent old = event("1900.00", T0);
        TransactionEvent boundary = event("1900.00", T0.plusSeconds(60));
        TransactionEvent recent = event("1900.00", T0.plusSeconds(200));
        add(old);
        add(boundary);
        add(recent);

        // Window for this event starts exactly at the boundary event: (start, now] keeps only later events.
        TransactionEvent now = event("600.00", T0.plusSeconds(60).plus(WINDOW));
        List<TransactionEvent> window = add(now);

        assertThat(window).extracting(TransactionEvent::transactionId)
                .containsExactly(recent.transactionId(), now.transactionId());
        // Expired entries are removed from Redis, not only filtered out of the result.
        assertThat(template.opsForZSet().zCard(key())).isEqualTo(2);
        Long ttlMillis = template.getExpire(key(), TimeUnit.MILLISECONDS);
        assertThat(ttlMillis).isBetween(Duration.ofMinutes(9).toMillis(), Duration.ofMinutes(10).toMillis());
    }

    @Test
    void excludesEventsLaterThanTheCurrentEventButKeepsThem() {
        TransactionEvent later = event("1900.00", T0.plusSeconds(30));
        add(later);
        TransactionEvent earlier = event("1900.00", T0); // arrives out of order

        assertThat(add(earlier)).extracting(TransactionEvent::transactionId)
                .containsExactly(earlier.transactionId());
        assertThat(template.opsForZSet().zCard(key())).isEqualTo(2);
    }

    @Test
    void storesAnIdenticalRedeliveredEventOnce() {
        TransactionEvent a = event("1900.00", T0);
        TransactionEvent b = event("1900.00", T0.plusSeconds(10));
        add(a);
        add(b);

        List<TransactionEvent> afterRedelivery = add(b);

        assertThat(afterRedelivery).extracting(TransactionEvent::transactionId)
                .containsExactly(a.transactionId(), b.transactionId());
        assertThat(template.opsForZSet().zCard(key())).isEqualTo(2);
    }

    @Test
    void matchesTheSeparateAddExpireReadCallsOnARandomSequence() {
        RollingWindowStore legacy = new RollingWindowStore(template);
        String legacyPayer = payer + "x";
        Random random = new Random(42);
        List<TransactionEvent> sent = new ArrayList<>();
        Instant t = T0;
        for (int i = 0; i < 200; i++) {
            t = t.plusSeconds(random.nextInt(90));
            // Occasionally replay an earlier event (redelivery) or send one slightly out of order.
            TransactionEvent e = (i > 5 && random.nextInt(10) == 0)
                    ? sent.get(random.nextInt(sent.size()))
                    : event(String.valueOf(50 + random.nextInt(1950)) + ".00", t.minusSeconds(random.nextInt(20)));
            sent.add(e);
            Instant windowStart = e.occurredAt().minus(WINDOW);

            List<TransactionEvent> viaScript = store.addAndGetWindow(merchant, payer, e, windowStart);

            legacy.add(merchant, legacyPayer, e);
            legacy.removeExpired(merchant, legacyPayer, windowStart);
            List<TransactionEvent> viaSeparateCalls = legacy.getWindow(merchant, legacyPayer, windowStart, e.occurredAt());

            assertThat(viaScript).as("event %d", i).isEqualTo(viaSeparateCalls);
        }
    }

    private List<TransactionEvent> add(TransactionEvent e) {
        return store.addAndGetWindow(merchant, payer, e, e.occurredAt().minus(WINDOW));
    }

    private String key() {
        return store.buildKey(merchant, payer);
    }

    private TransactionEvent event(String amount, Instant at) {
        return new TransactionEvent(UUID.randomUUID(), merchant, "Merchant", payer, new BigDecimal(amount),
                null, "device-1", TransactionStatus.SUCCESS, at, null);
    }

    private static List<String> amounts(List<TransactionEvent> events) {
        return events.stream().map(e -> e.amount().toPlainString()).toList();
    }
}
