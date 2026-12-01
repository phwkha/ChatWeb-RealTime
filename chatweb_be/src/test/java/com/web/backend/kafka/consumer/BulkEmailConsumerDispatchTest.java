package com.web.backend.kafka.consumer;

import com.web.backend.common.UserStatus;
import com.web.backend.kafka.payload.BulkEmailPayload;
import com.web.backend.kafka.payload.EmailPayload;
import com.web.backend.kafka.producer.BulkEmailProducer;
import com.web.backend.repository.UserRepository;
import com.web.backend.repository.projection.EmailRecipientProjection;
import com.web.backend.service.ConsumerDeduplicationService;
import com.web.backend.service.EmailService;
import com.web.backend.service.BulkEmailRateLimiter;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@ExtendWith(MockitoExtension.class)
class BulkEmailConsumerDispatchTest {
    @Mock UserRepository users;
    @Mock BulkEmailProducer producer;
    @Mock ConsumerDeduplicationService dedup;
    @Mock Acknowledgment ack;
    @Mock EmailService emailService;
    @Mock BulkEmailRateLimiter rateLimiter;
    private ValidatorFactory validatorFactory;
    private BulkEmailConsumer consumer;
    private final BulkEmailPayload page = new BulkEmailPayload("broadcast-1", "Notice", "Body", 0, 10L);

    @BeforeEach
    void setUp() {
        validatorFactory = Validation.buildDefaultValidatorFactory();
        consumer = new BulkEmailConsumer(emailService, dedup, rateLimiter, users, producer,
                validatorFactory.getValidator());
        ReflectionTestUtils.setField(consumer, "batchSize", 2);
        ReflectionTestUtils.setField(consumer, "publishTimeout", Duration.ofSeconds(20));
        lenient().doAnswer(invocation -> {
            invocation.getArgument(3, ConsumerDeduplicationService.EventAction.class).run();
            return true;
        }).when(dedup).executeOnce(anyString(), anyString(), any(), any());
    }

    @AfterEach
    void tearDown() {
        validatorFactory.close();
    }

    @Test
    void startsWithTheCurrentUpperBoundAndPublishesOneTaskPerRecipient() {
        var initial = BulkEmailPayload.create("Notice", "Body");
        when(users.findMaxUserId()).thenReturn(10L);
        recipients(List.of(new EmailRecipientProjection(2L, "user@example.com")));
        when(producer.sendBulkTextEmailTask(any())).thenReturn(CompletableFuture.completedFuture(null));
        consumer.consumeBroadcastTask(initial, ack);
        verify(producer).sendBulkTextEmailTask(argThat(mail -> mail.eventId().equals(initial.broadcastId() + ":2")
                && mail.to().equals("user@example.com") && mail.subject().equals("Notice")
                && mail.content().equals("Body")));
        verify(producer, never()).sendBroadcastEmailTask(any());
        verify(ack).acknowledge();
    }

    @Test
    void publishesTheNextPageOnlyAfterEveryEmailIsConfirmedAndThenWaitsForThatPage() throws Exception {
        recipients(List.of(new EmailRecipientProjection(2L, "first@example.com"),
                new EmailRecipientProjection(3L, "second@example.com")));
        var mailConfirmation = new CompletableFuture<SendResult<String, Object>>();
        var pageConfirmation = new CompletableFuture<SendResult<String, Object>>();
        var mailsPublished = new CountDownLatch(2);
        var nextPagePublished = new CountDownLatch(1);
        when(producer.sendBulkTextEmailTask(any())).thenAnswer(invocation -> {
            mailsPublished.countDown();
            return mailConfirmation;
        });
        when(producer.sendBroadcastEmailTask(any())).thenAnswer(invocation -> {
            nextPagePublished.countDown();
            return pageConfirmation;
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var processing = executor.submit(() -> consumer.consumeBroadcastTask(page, ack));
            try {
                assertThat(mailsPublished.await(3, TimeUnit.SECONDS)).isTrue();
                verify(ack, never()).acknowledge();
                verify(producer, never()).sendBroadcastEmailTask(any());
                mailConfirmation.complete(null);
                assertThat(nextPagePublished.await(3, TimeUnit.SECONDS)).isTrue();
                verify(ack, never()).acknowledge();
            } finally {
                mailConfirmation.complete(null);
                pageConfirmation.complete(null);
            }
            processing.get(3, TimeUnit.SECONDS);
        }
        verify(producer).sendBroadcastEmailTask(new BulkEmailPayload("broadcast-1", "Notice", "Body", 3, 10L));
        verify(ack).acknowledge();
        verify(users, never()).findMaxUserId();
    }

    @Test
    void failedPartialPublicationKeepsStableIdsAndDoesNotAcknowledgeOrAdvance() {
        recipients(List.of(new EmailRecipientProjection(2L, "first@example.com"),
                new EmailRecipientProjection(3L, "second@example.com")));
        when(producer.sendBulkTextEmailTask(any())).thenReturn(CompletableFuture.completedFuture(null),
                CompletableFuture.failedFuture(new IllegalStateException("Kafka unavailable")),
                CompletableFuture.completedFuture(null), CompletableFuture.completedFuture(null));
        when(producer.sendBroadcastEmailTask(any())).thenReturn(CompletableFuture.completedFuture(null));
        assertThatThrownBy(() -> consumer.consumeBroadcastTask(page, ack)).hasRootCauseInstanceOf(IllegalStateException.class);
        verify(ack, never()).acknowledge();
        verify(producer, never()).sendBroadcastEmailTask(any());
        consumer.consumeBroadcastTask(page, ack);
        var sent = ArgumentCaptor.forClass(EmailPayload.class);
        verify(producer, times(4)).sendBulkTextEmailTask(sent.capture());
        assertThat(sent.getAllValues()).extracting(EmailPayload::eventId)
                .containsExactly("broadcast-1:2", "broadcast-1:3", "broadcast-1:2", "broadcast-1:3");
        verify(ack).acknowledge();
    }

    @Test
    void invalidAddressesAreSkippedButTheCursorStillAdvancesPastThem() {
        recipients(List.of(new EmailRecipientProjection(2L, "user@example.com"),
                new EmailRecipientProjection(3L, "invalid-address")));
        when(producer.sendBulkTextEmailTask(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(producer.sendBroadcastEmailTask(any())).thenReturn(CompletableFuture.completedFuture(null));
        consumer.consumeBroadcastTask(page, ack);
        verify(producer).sendBulkTextEmailTask(argThat(mail -> mail.to().equals("user@example.com")));
        verify(producer).sendBroadcastEmailTask(page.nextPage(3, 10));
        verify(ack).acknowledge();
    }

    @Test
    void failedContinuationIsNotAcknowledged() {
        recipients(List.of(new EmailRecipientProjection(2L, "first@example.com"),
                new EmailRecipientProjection(3L, "second@example.com")));
        when(producer.sendBulkTextEmailTask(any())).thenReturn(CompletableFuture.completedFuture(null));
        when(producer.sendBroadcastEmailTask(any())).thenReturn(CompletableFuture.failedFuture(
                new IllegalStateException("Next page rejected")));
        assertThatThrownBy(() -> consumer.consumeBroadcastTask(page, ack)).hasRootCauseInstanceOf(IllegalStateException.class);
        verify(ack, never()).acknowledge();
    }

    @Test
    void publicationTimeoutDoesNotAcknowledge() {
        recipients(List.of(new EmailRecipientProjection(2L, "user@example.com")));
        ReflectionTestUtils.setField(consumer, "publishTimeout", Duration.ofMillis(100));
        when(producer.sendBulkTextEmailTask(any())).thenReturn(new CompletableFuture<>());
        assertThatThrownBy(() -> consumer.consumeBroadcastTask(page, ack)).isInstanceOf(java.util.concurrent.TimeoutException.class);
        verify(ack, never()).acknowledge();
    }

    @Test
    void emptyAudienceFinishesWithoutPublishingAnotherPage() {
        recipients(List.of());
        consumer.consumeBroadcastTask(page, ack);
        verifyNoInteractions(producer);
        verify(ack).acknowledge();
    }

    @Test
    void completedPageDoesNotQueryOrPublishAgain() {
        doReturn(false).when(dedup).executeOnce(anyString(), anyString(), any(), any());
        consumer.consumeBroadcastTask(page, ack);
        verifyNoInteractions(users, producer);
        verify(ack).acknowledge();
    }

    @Test
    void malformedPagesAreDiscardedWithoutQueryingUsers() {
        consumer.consumeBroadcastTask(null, ack);
        consumer.consumeBroadcastTask(new BulkEmailPayload("id", "Notice", "Body", -1, 10L), ack);
        consumer.consumeBroadcastTask(new BulkEmailPayload("id", "Notice", "Body", 20, 10L), ack);
        consumer.consumeBroadcastTask(new BulkEmailPayload("id", "Notice", "Body", 1, null), ack);
        verifyNoInteractions(users, producer, dedup);
        verify(ack, times(4)).acknowledge();
    }

    @Test
    void invalidBatchSettingsFailAtStartup() {
        ReflectionTestUtils.setField(consumer, "batchSize", 0);
        assertThatThrownBy(consumer::validateConfiguration)
                .isInstanceOf(com.web.backend.exception.custom.MessageProcessingException.class);
    }

    private void recipients(List<EmailRecipientProjection> recipients) {
        when(users.findEmailRecipients(0, 10, UserStatus.ACTIVE, PageRequest.of(0, 2))).thenReturn(recipients);
    }
}
