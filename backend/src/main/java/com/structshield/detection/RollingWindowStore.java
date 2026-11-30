package com.structshield.detection;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.structshield.ingestion.TransactionEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

@Component
public class RollingWindowStore {

    private static final Logger log = LoggerFactory.getLogger(RollingWindowStore.class);
    private static final Duration WINDOW_KEY_TTL = Duration.ofMinutes(10);

    /**
     * Adds an event and reads its window in one round trip. Loaded once; Spring runs it with EVALSHA
     * and falls back to EVAL only if Redis has not cached the script yet.
     */
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> ADD_AND_GET_WINDOW = RedisScript.of(
            new ClassPathResource("redis/add-and-get-window.lua"), List.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RollingWindowStore(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
    }

    public String buildKey(String merchantId, String payerId) {
        return "window:" + merchantId + ":" + payerId;
    }

    /**
     * Atomically adds {@code event} to the merchant/payer window, removes entries at or before
     * {@code windowStart}, refreshes the key TTL, and returns the events scored in
     * [{@code windowStart}, event time]. Equivalent to {@link #add}, {@link #removeExpired} and
     * {@link #getWindow} called in sequence, but in a single Redis round trip.
     * Identical events serialize to identical members, so a redelivered event is stored once.
     */
    public List<TransactionEvent> addAndGetWindow(String merchantId, String payerId,
                                                  TransactionEvent event, Instant windowStart) {
        String key = buildKey(merchantId, payerId);
        String member;
        try {
            member = objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            // Same outcome as the separate calls: the event is not stored, but the window is still read.
            log.error("Failed to serialize transaction event [{}] for Redis window", event.transactionId(), e);
            removeExpired(merchantId, payerId, windowStart);
            return getWindow(merchantId, payerId, windowStart, event.occurredAt());
        }
        @SuppressWarnings("unchecked")
        List<String> members = redisTemplate.execute(ADD_AND_GET_WINDOW, List.of(key),
                Long.toString(event.occurredAt().toEpochMilli()),
                member,
                Long.toString(windowStart.toEpochMilli()),
                Long.toString(WINDOW_KEY_TTL.toMillis()));
        return deserialize(key, members);
    }

    public void add(String merchantId, String payerId, TransactionEvent event) {
        String key = buildKey(merchantId, payerId);
        double score = event.occurredAt().toEpochMilli();

        try {
            String jsonValue = objectMapper.writeValueAsString(event);
            redisTemplate.opsForZSet().add(key, jsonValue, score);
            redisTemplate.expire(key, WINDOW_KEY_TTL);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize transaction event [{}] for Redis window", event.transactionId(), e);
        }
    }

    public List<TransactionEvent> getWindow(String merchantId, String payerId, Instant windowStart, Instant windowEnd) {
        String key = buildKey(merchantId, payerId);
        double minScore = windowStart.toEpochMilli();
        double maxScore = windowEnd.toEpochMilli();

        Set<String> members = redisTemplate.opsForZSet().rangeByScore(key, minScore, maxScore);
        return deserialize(key, members);
    }

    public long removeExpired(String merchantId, String payerId, Instant expiryThreshold) {
        String key = buildKey(merchantId, payerId);
        double maxExpiredScore = expiryThreshold.toEpochMilli();
        Long removedCount = redisTemplate.opsForZSet().removeRangeByScore(key, Double.NEGATIVE_INFINITY, maxExpiredScore);
        return removedCount != null ? removedCount : 0L;
    }

    public void cleanup(String merchantId, String payerId) {
        String key = buildKey(merchantId, payerId);
        redisTemplate.delete(key);
    }

    private List<TransactionEvent> deserialize(String key, java.util.Collection<String> members) {
        if (members == null || members.isEmpty()) {
            return Collections.emptyList();
        }
        List<TransactionEvent> events = new ArrayList<>(members.size());
        for (String member : members) {
            try {
                events.add(objectMapper.readValue(member, TransactionEvent.class));
            } catch (JsonProcessingException e) {
                log.warn("Corrupt transaction record found in Redis key [{}]: {}", key, member);
            }
        }
        return events;
    }
}
