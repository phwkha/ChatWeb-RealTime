package com.web.backend.service;

import com.web.backend.exception.custom.MessageProcessingException;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class BulkEmailRateLimiter {
    private static final String RATE_KEY_STRING = "email:bulk:smtp-rate";
    private static final String LIMIT_FAILED_STRING = "Could not acquire bulk email send permit";
    private static final String INVALID_CONFIG_STRING = "Invalid bulk email rate limit configuration";
    private static final DefaultRedisScript<Long> PERMIT_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('SET', KEYS[1], '1', 'NX', 'PX', ARGV[1]) then
                return 0
            end
            return math.max(1, redis.call('PTTL', KEYS[1]))
            """, Long.class);

    private final StringRedisTemplate redis;

    @Value("${app.email.bulk.min-send-interval}")
    private Duration minSendInterval;

    @Value("${app.email.bulk.max-rate-wait}")
    private Duration maxWait;

    @PostConstruct
    void validateConfiguration() {
        if (minSendInterval == null || maxWait == null || minSendInterval.toMillis() < 1 || maxWait.toMillis() < 1
                || maxWait.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new MessageProcessingException(INVALID_CONFIG_STRING);
        }
    }

    public void awaitPermit() {
        long deadline = System.nanoTime() + maxWait.toNanos();
        do {
            Long delay = redis.execute(PERMIT_SCRIPT, List.of(RATE_KEY_STRING),
                    Long.toString(minSendInterval.toMillis()));
            if (delay == null) throw new MessageProcessingException(LIMIT_FAILED_STRING);
            if (delay == 0) return;
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(Duration.ofMillis(Math.min(delay, 1000)).toNanos(), remaining));
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new MessageProcessingException(LIMIT_FAILED_STRING, failure);
            }
        } while (System.nanoTime() < deadline);
        throw new MessageProcessingException(LIMIT_FAILED_STRING);
    }
}
