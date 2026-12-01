package com.web.backend.kafka.consumer;

import com.web.backend.kafka.payload.EmailPayload;
import com.web.backend.service.BulkEmailRateLimiter;
import com.web.backend.service.ConsumerDeduplicationService;
import com.web.backend.service.EmailService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.mail.MailSendException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

@ExtendWith(MockitoExtension.class)
class BulkEmailConsumerTest {
    @Mock EmailService emailService;
    @Mock ConsumerDeduplicationService dedup;
    @Mock BulkEmailRateLimiter limiter;
    @Mock Acknowledgment ack;
    @InjectMocks BulkEmailConsumer consumer;
    private final EmailPayload mail = new EmailPayload("broadcast:42", "TEXT", "user@example.com", null, null,
            "Notice", "Body");

    @BeforeEach
    void setUp() {
        lenient().doAnswer(invocation -> {
            invocation.getArgument(3, ConsumerDeduplicationService.EventAction.class).run();
            return true;
        }).when(dedup).executeOnce(anyString(), anyString(), any(), any());
    }

    @Test
    void obtainsTheSharedPermitBeforeSmtpAndAcknowledgesOnlyAfterSuccess() {
        consumer.consumeEmailTask(mail, ack);
        var order = inOrder(limiter, emailService, ack);
        order.verify(limiter).awaitPermit();
        order.verify(emailService).sendTextEmail(mail.to(), mail.subject(), mail.content());
        order.verify(ack).acknowledge();
    }

    @Test
    void duplicatesDoNotConsumeAPermitOrSendAgain() {
        doReturn(false).when(dedup).executeOnce(anyString(), anyString(), any(), any());
        consumer.consumeEmailTask(mail, ack);
        verifyNoInteractions(limiter, emailService);
        verify(ack).acknowledge();
    }

    @Test
    void smtpFailureLeavesTheDeliveryUnacknowledged() {
        var failure = new MailSendException("SMTP unavailable");
        doThrow(failure).when(emailService).sendTextEmail(mail.to(), mail.subject(), mail.content());
        assertThatThrownBy(() -> consumer.consumeEmailTask(mail, ack)).isSameAs(failure);
        verify(ack, never()).acknowledge();
    }

    @Test
    void unavailableLimiterDoesNotSendOrAcknowledge() {
        var failure = new org.springframework.dao.DataAccessResourceFailureException("Redis unavailable");
        doThrow(failure).when(limiter).awaitPermit();
        assertThatThrownBy(() -> consumer.consumeEmailTask(mail, ack)).isSameAs(failure);
        verifyNoInteractions(emailService);
        verify(ack, never()).acknowledge();
    }

    @Test
    void malformedTasksAndOtpAreNotSentByTheBulkWorker() {
        consumer.consumeEmailTask(null, ack);
        consumer.consumeEmailTask(EmailPayload.createOtpEvent("user@example.com", "user", "123456"), ack);
        consumer.consumeEmailTask(EmailPayload.createTextEvent(" ", "Notice", "Body"), ack);
        verifyNoInteractions(emailService, limiter, dedup);
        verify(ack, times(3)).acknowledge();
    }
}
