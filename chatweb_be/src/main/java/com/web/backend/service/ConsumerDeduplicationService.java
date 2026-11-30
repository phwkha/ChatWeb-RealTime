package com.web.backend.service;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;

import com.web.backend.exception.custom.MessageProcessingException;

import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j(topic = "CONSUMER-DEDUP-SERVICE")
public class ConsumerDeduplicationService {

    private final StringRedisTemplate stringRedisTemplate;

    private final TaskScheduler taskScheduler;

    @Value("${app.kafka.dedup.processing-ttl:30s}")
    private Duration processingTtl = Duration.ofSeconds(30);

    private static final String CLAIM_PREFIX = "kafka:dedup:v2:";
    private static final String STATUS_COMPLETED = "COMPLETED";
    private static final String PROCESSING_PREFIX = "PROCESSING:";
    private static final String DELIMITER_STRING = ":";
    private static final String BUSY_STRING = "Consumer event is already being processed";
    private static final String LOST_CLAIM_STRING = "Consumer event processing ownership has expired";
    private static final String INVALID_CLAIM_STRING = "Invalid consumer event claim or duration";
    private static final String PROCESSING_FAILED_STRING = "Consumer event processing failed";

    private static final DefaultRedisScript<Long> COMPLETE_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
                return 1
            end
            return 0
            """, Long.class);

    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private static final DefaultRedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """, Long.class);

    public ConsumerDeduplicationService(StringRedisTemplate stringRedisTemplate,
            @Qualifier("consumerDeduplicationTaskScheduler") TaskScheduler taskScheduler) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.taskScheduler = taskScheduler;
    }

    public enum Status {
        ACQUIRED, BUSY, COMPLETED
    }

    public record Claim(String key, String token, Status status, Duration leaseTtl) {
    }

    @FunctionalInterface
    public interface EventAction {
        void run() throws Exception;
    }

    public Claim tryAcquire(String consumerName, String eventId, Duration leaseTtl) {
        validateDuration(leaseTtl);
        if (consumerName == null || consumerName.isBlank() || eventId == null || eventId.isBlank()) {
            throw new MessageProcessingException(INVALID_CLAIM_STRING);
        }
        String key = CLAIM_PREFIX + consumerName + DELIMITER_STRING + eventId;
        String token = PROCESSING_PREFIX + UUID.randomUUID();
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, token, leaseTtl);
        if (Boolean.TRUE.equals(acquired)) {
            return new Claim(key, token, Status.ACQUIRED, leaseTtl);
        }
        String value = stringRedisTemplate.opsForValue().get(key);
        Status status = STATUS_COMPLETED.equals(value) ? Status.COMPLETED : Status.BUSY;
        return new Claim(key, null, status, leaseTtl);
    }

    public void markCompleted(Claim claim, Duration completedTtl) {
        validateOwnedClaim(claim);
        validateDuration(completedTtl);
        Long result = stringRedisTemplate.execute(COMPLETE_SCRIPT, List.of(claim.key()),
                claim.token(), STATUS_COMPLETED, String.valueOf(completedTtl.toMillis()));
        if (!Long.valueOf(1).equals(result)) {
            throw new MessageProcessingException(LOST_CLAIM_STRING);
        }
    }

    public void release(Claim claim) {
        validateOwnedClaim(claim);
        stringRedisTemplate.execute(RELEASE_SCRIPT, List.of(claim.key()), claim.token());
    }

    public boolean executeOnce(String consumerName, String eventId, Duration completedTtl, EventAction action) {
        // Older Avro events lack an eventId. Deliver them without deduplication
        // so distinct edits or reactions are not suppressed.
        if (eventId == null || eventId.isBlank()) {
            runAction(action);
            return true;
        }
        validateDuration(completedTtl);
        Claim claim = tryAcquire(consumerName, eventId, processingTtl);
        if (claim.status() == Status.COMPLETED) {
            return false;
        }
        if (claim.status() == Status.BUSY) {
            throw new MessageProcessingException(BUSY_STRING);
        }

        ScheduledFuture<?> renewal = null;
        try {
            Duration interval = Duration.ofMillis(Math.max(1, claim.leaseTtl().toMillis() / 3));
            renewal = taskScheduler.scheduleAtFixedRate(() -> renew(claim), interval);
            runAction(action);
            markCompleted(claim, completedTtl);
            return true;
        } catch (RuntimeException | Error failure) {
            try {
                release(claim);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        } finally {
            if (renewal != null) {
                renewal.cancel(false);
            }
        }
    }

    private void renew(Claim claim) {
        try {
            stringRedisTemplate.execute(RENEW_SCRIPT, List.of(claim.key()),
                    claim.token(), String.valueOf(claim.leaseTtl().toMillis()));
        } catch (RuntimeException failure) {
            // Completion checks ownership even when renewal fails.
            log.warn("Could not renew consumer claim '{}': {}", claim.key(), failure.getClass().getSimpleName());
        }
    }

    private void runAction(EventAction action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            throw failure;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new MessageProcessingException(PROCESSING_FAILED_STRING, failure);
        } catch (Exception failure) {
            throw new MessageProcessingException(PROCESSING_FAILED_STRING, failure);
        }
    }

    private void validateOwnedClaim(Claim claim) {
        if (claim == null || claim.status() != Status.ACQUIRED || claim.token() == null) {
            throw new MessageProcessingException(INVALID_CLAIM_STRING);
        }
    }

    private void validateDuration(Duration duration) {
        if (duration == null || duration.isNegative() || duration.toMillis() < 1) {
            throw new MessageProcessingException(INVALID_CLAIM_STRING);
        }
    }

}
