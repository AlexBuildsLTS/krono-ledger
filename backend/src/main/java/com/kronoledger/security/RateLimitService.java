package com.kronoledger.security;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * Enforces per-API-key sliding-window rate limits atomically in Redis via Lua script.
 * Fails open on Redis connectivity errors so transient cache outages do not block payment traffic.
 */
@Service
public class RateLimitService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);
    private static final long WINDOW_MS = 60_000L;
    private static final String KEY_PREFIX = "krono:rl:";

    private final StringRedisTemplate redisTemplate;
    private final MeterRegistry meterRegistry;
    private final DefaultRedisScript<List<Long>> slidingWindowScript;
    private final boolean enabled;
    private final int requestsPerMinute;

    public RateLimitService(
            StringRedisTemplate redisTemplate,
            MeterRegistry meterRegistry,
            @Value("${krono.rate-limit.enabled:true}") boolean enabled,
            @Value("${krono.rate-limit.requests-per-minute:120}") int requestsPerMinute
    ) {
        this.redisTemplate = redisTemplate;
        this.meterRegistry = meterRegistry;
        this.enabled = enabled;
        this.requestsPerMinute = Math.max(1, requestsPerMinute);

        @SuppressWarnings("unchecked")
        Class<List<Long>> resultType = (Class<List<Long>>) (Class<?>) List.class;
        this.slidingWindowScript = new DefaultRedisScript<>();
        this.slidingWindowScript.setLocation(new ClassPathResource("scripts/sliding_window_rate_limit.lua"));
        this.slidingWindowScript.setResultType(resultType);
    }

    public RateLimitDecision checkAllowed(UUID apiKeyId) {
        return checkAllowed(apiKeyId.toString(), requestsPerMinute);
    }

    /** Executes the atomic Redis sorted-set sliding-window check for the given subject and limit. */
    public RateLimitDecision checkAllowed(String subjectKey, int limit) {
        if (!enabled) {
            return new RateLimitDecision(true, limit, limit, 0L);
        }

        int safeLimit = Math.max(1, limit);
        long nowMs = Instant.now().toEpochMilli();
        String member = nowMs + ":" + UUID.randomUUID();
        String redisKey = KEY_PREFIX + subjectKey;

        try {
            List<Long> result = redisTemplate.execute(
                    slidingWindowScript,
                    List.of(redisKey),
                    String.valueOf(nowMs),
                    String.valueOf(WINDOW_MS),
                    String.valueOf(safeLimit),
                    member
            );

            if (result == null || result.size() < 2) {
                return new RateLimitDecision(true, safeLimit, safeLimit, 0L);
            }

            long allowedFlag = result.get(0);
            long remaining = Math.max(0L, result.get(1));
            boolean allowed = allowedFlag == 1L;
            if (!allowed) {
                meterRegistry.counter("krono.rate_limit.rejected").increment();
            }
            return new RateLimitDecision(allowed, safeLimit, remaining, allowed ? 0L : WINDOW_MS / 1000L);
        } catch (Exception ex) {
            meterRegistry.counter("krono.rate_limit.redis_errors").increment();
            log.warn("Rate limiter failed open due to Redis error: {}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return new RateLimitDecision(true, safeLimit, safeLimit, 0L);
        }
    }

    public record RateLimitDecision(boolean allowed, int limit, long remaining, long retryAfterSeconds) {}
}
