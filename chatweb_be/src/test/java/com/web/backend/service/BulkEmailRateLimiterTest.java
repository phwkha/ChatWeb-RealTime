package com.web.backend.service;

import com.web.backend.exception.custom.MessageProcessingException;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@ExtendWith(MockitoExtension.class)
class BulkEmailRateLimiterTest {
    @Mock StringRedisTemplate redis;
    @InjectMocks BulkEmailRateLimiter limiter;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(limiter, "minSendInterval", Duration.ofMillis(10));
        ReflectionTestUtils.setField(limiter, "maxWait", Duration.ofSeconds(20));
    }

    @Test
    void busyPermitIsRetriedBeforeAllowingTheSend() {
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), anyString()))
                .thenReturn(1L, 0L);
        limiter.awaitPermit();
        verify(redis, times(2)).execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                eq(java.util.List.of("email:bulk:smtp-rate")), eq("10"));
    }

    @Test
    void missingRedisResultDoesNotAllowUnthrottledSending() {
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), anyString()))
                .thenReturn(null);
        assertThatThrownBy(limiter::awaitPermit).isInstanceOf(MessageProcessingException.class);
    }

    @Test
    void invalidRateSettingsFailAtStartup() {
        ReflectionTestUtils.setField(limiter, "minSendInterval", Duration.ZERO);
        assertThatThrownBy(limiter::validateConfiguration).isInstanceOf(MessageProcessingException.class);
    }

    @Test
    void redisFailurePropagates() {
        var failure = new org.springframework.dao.DataAccessResourceFailureException("Redis unavailable");
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), anyString()))
                .thenThrow(failure);
        assertThatThrownBy(limiter::awaitPermit).isSameAs(failure);
    }

    @Test
    void waitingHasABoundedDeadline() {
        ReflectionTestUtils.setField(limiter, "maxWait", Duration.ofMillis(5));
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), anyString()))
                .thenReturn(1000L);
        assertThatThrownBy(limiter::awaitPermit).isInstanceOf(MessageProcessingException.class);
    }

    @Test
    void interruptionIsPreservedForWorkerShutdown() {
        when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(), anyList(), anyString()))
                .thenReturn(1000L);
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(limiter::awaitPermit).isInstanceOf(MessageProcessingException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }
}
