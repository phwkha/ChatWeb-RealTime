package com.web.backend.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.TaskScheduler;
import org.mockito.ArgumentCaptor;
import com.web.backend.exception.custom.MessageProcessingException;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ConsumerDeduplicationServiceTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private TaskScheduler taskScheduler;

    @Mock
    private ScheduledFuture<?> renewal;

    @InjectMocks
    private ConsumerDeduplicationService dedupService;

    @BeforeEach
    void setUp() {
        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(valueOperations.setIfAbsent(anyString(), startsWith("PROCESSING:"), any(Duration.class)))
                .thenReturn(true);
        lenient().doReturn(renewal).when(taskScheduler)
                .scheduleAtFixedRate(any(Runnable.class), any(Duration.class));
        lenient().doReturn(1L).when(stringRedisTemplate)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void tryAcquire_ClaimsProcessingWithoutMarkingCompleted() {
        var claim = dedupService.tryAcquire("email", "evt", Duration.ofSeconds(30));

        assertEquals(ConsumerDeduplicationService.Status.ACQUIRED, claim.status());
        assertEquals("kafka:dedup:v2:email:evt", claim.key());
        assertTrue(claim.token().startsWith("PROCESSING:"));
        verify(stringRedisTemplate, never()).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    void executeOnce_CompletedEventDoesNotRunAction() {
        when(valueOperations.setIfAbsent(anyString(), startsWith("PROCESSING:"), any(Duration.class)))
                .thenReturn(false);
        when(valueOperations.get("kafka:dedup:v2:email:evt")).thenReturn("COMPLETED");
        Runnable action = mock(Runnable.class);

        assertFalse(dedupService.executeOnce("email", "evt", Duration.ofHours(24), action::run));

        verifyNoInteractions(action, taskScheduler);
    }

    @Test
    void executeOnce_BusyOrIndeterminateClaimMustRetry() {
        when(valueOperations.setIfAbsent(anyString(), startsWith("PROCESSING:"), any(Duration.class)))
                .thenReturn(false);
        when(valueOperations.get("kafka:dedup:v2:email:evt")).thenReturn("PROCESSING:other").thenReturn(null);
        Runnable action = mock(Runnable.class);

        assertThrows(MessageProcessingException.class,
                () -> dedupService.executeOnce("email", "evt", Duration.ofHours(24), action::run));
        assertThrows(MessageProcessingException.class,
                () -> dedupService.executeOnce("email", "evt", Duration.ofHours(24), action::run));

        verifyNoInteractions(action, taskScheduler);
    }

    @Test
    void executeOnce_MarksCompletedOnlyAfterActionAndCancelsRenewal() {
        assertTrue(dedupService.executeOnce("email", "evt", Duration.ofHours(24), () -> {
            verify(stringRedisTemplate, never())
                    .execute(any(RedisScript.class), anyList(), any(Object[].class));
        }));

        verify(stringRedisTemplate).execute(any(RedisScript.class), eq(List.of("kafka:dedup:v2:email:evt")),
                startsWith("PROCESSING:"), eq("COMPLETED"), eq("86400000"));
        verify(renewal).cancel(false);
    }

    @Test
    void executeOnce_ActionFailureReleasesOwnedClaimAndPreservesFailure() {
        RuntimeException failure = new RuntimeException("SMTP failed");

        assertSame(failure, assertThrows(RuntimeException.class,
                () -> dedupService.executeOnce("email", "evt", Duration.ofHours(24), () -> {
                    throw failure;
                })));

        verify(stringRedisTemplate).execute(any(RedisScript.class), eq(List.of("kafka:dedup:v2:email:evt")),
                startsWith("PROCESSING:"));
        verify(renewal).cancel(false);
    }

    @Test
    void executeOnce_CheckedFailureIsWrappedAndClaimReleased() {
        Exception failure = new Exception("Routing failed");

        MessageProcessingException result = assertThrows(MessageProcessingException.class,
                () -> dedupService.executeOnce("chat_push", "evt", Duration.ofMinutes(10), () -> {
                    throw failure;
                }));

        assertSame(failure, result.getCause());
        verify(renewal).cancel(false);
    }

    @Test
    void executeOnce_InterruptionPreservesTheThreadInterruptFlag() {
        try {
            assertThrows(MessageProcessingException.class,
                    () -> dedupService.executeOnce("email", "evt", Duration.ofHours(24), () -> {
                        throw new InterruptedException();
                    }));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(renewal).cancel(false);
    }

    @Test
    void executeOnce_CleanupFailureDoesNotHideOriginalFailure() {
        RuntimeException original = new RuntimeException("SMTP failed");
        RuntimeException cleanup = new RuntimeException("Redis unavailable");
        doThrow(cleanup).when(stringRedisTemplate)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));

        RuntimeException result = assertThrows(RuntimeException.class,
                () -> dedupService.executeOnce("email", "evt", Duration.ofHours(24), () -> {
                    throw original;
                }));

        assertSame(original, result);
        assertArrayEquals(new Throwable[] { cleanup }, result.getSuppressed());
        verify(renewal).cancel(false);
    }

    @Test
    void executeOnce_SchedulerFailureReleasesClaimWithoutRunningAction() {
        doThrow(new RejectedExecutionException()).when(taskScheduler)
                .scheduleAtFixedRate(any(Runnable.class), any(Duration.class));
        Runnable action = mock(Runnable.class);

        assertThrows(RejectedExecutionException.class,
                () -> dedupService.executeOnce("email", "evt", Duration.ofHours(24), action::run));

        verifyNoInteractions(action);
        verify(stringRedisTemplate).execute(any(RedisScript.class), anyList(), startsWith("PROCESSING:"));
    }

    @Test
    void markCompleted_LostOwnershipFailsInsteadOfConfirmingDelivery() {
        var claim = dedupService.tryAcquire("email", "evt", Duration.ofSeconds(30));
        doReturn(0L).when(stringRedisTemplate)
                .execute(any(RedisScript.class), anyList(), any(Object[].class));

        assertThrows(MessageProcessingException.class,
                () -> dedupService.markCompleted(claim, Duration.ofHours(24)));
    }

    @Test
    void renewalFailureIsContainedAndFinalCompletionStillChecksOwnership() {
        dedupService.executeOnce("email", "evt", Duration.ofHours(24), () -> {
            ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
            verify(taskScheduler).scheduleAtFixedRate(task.capture(), any(Duration.class));
            doThrow(new RuntimeException("Redis unavailable")).when(stringRedisTemplate)
                    .execute(any(RedisScript.class), anyList(), anyString(), anyString());
            assertDoesNotThrow(() -> task.getValue().run());
        });

        verify(stringRedisTemplate).execute(any(RedisScript.class), anyList(),
                startsWith("PROCESSING:"), eq("COMPLETED"), eq("86400000"));
    }

    @Test
    void invalidIdentifiersDurationsAndClaimsAreRejected() {
        assertThrows(MessageProcessingException.class,
                () -> dedupService.tryAcquire(null, "evt", Duration.ofSeconds(30)));
        assertThrows(MessageProcessingException.class,
                () -> dedupService.tryAcquire("email", " ", Duration.ofSeconds(30)));
        for (Duration ttl : List.of(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(1))) {
            assertThrows(MessageProcessingException.class, () -> dedupService.tryAcquire("email", "evt", ttl));
        }
        assertThrows(MessageProcessingException.class, () -> dedupService.tryAcquire("email", "evt", null));
        assertThrows(MessageProcessingException.class, () -> dedupService.release(null));
        assertThrows(MessageProcessingException.class, () -> dedupService.markCompleted(
                new ConsumerDeduplicationService.Claim("key", null, ConsumerDeduplicationService.Status.BUSY,
                        Duration.ofSeconds(30)), Duration.ofHours(24)));
    }

    @Test
    void legacyEventsWithoutIdAreDeliveredWithoutCreatingCompletionMarkers() {
        Runnable action = mock(Runnable.class);
        assertTrue(dedupService.executeOnce("chat_push", null, Duration.ofMinutes(10), action::run));
        assertTrue(dedupService.executeOnce("chat_push", " ", Duration.ofMinutes(10), action::run));

        verify(action, times(2)).run();
        verifyNoInteractions(stringRedisTemplate, taskScheduler);
    }
}
