package com.web.backend.kafka.consumer;

import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mail.MailSendException;

import com.web.backend.kafka.payload.EmailPayload;
import com.web.backend.service.ConsumerDeduplicationService;
import com.web.backend.service.EmailService;
import com.web.backend.service.EmailOtpValidationService;

@ExtendWith(MockitoExtension.class)
class EmailConsumerTest {

    @Mock
    private EmailService emailService;

    @Mock
    private Acknowledgment acknowledgment;

    @Mock
    private ConsumerDeduplicationService dedupService;

    @Mock
    private EmailOtpValidationService otpValidationService;

    @InjectMocks
    private EmailConsumer emailConsumer;

    @BeforeEach
    void setUp() {
        lenient().when(otpValidationService.isCurrent(any(EmailPayload.class))).thenReturn(true);
        lenient().doAnswer(invocation -> {
            invocation.getArgument(3, ConsumerDeduplicationService.EventAction.class).run();
            return true;
        }).when(dedupService).executeOnce(
                anyString(),
                nullable(String.class),
                any(Duration.class),
                any(ConsumerDeduplicationService.EventAction.class));
    }

    @Test
    void testConsumeEmailTask_OtpEvent() {
        EmailPayload payload = EmailPayload.createOtpEvent("user@example.com", "John Doe", "123456",
                "register:user@example.com");

        emailConsumer.consumeEmailTask(payload, acknowledgment);

        verify(emailService).sendOtpEmail("user@example.com", "John Doe", "123456");
        verify(acknowledgment).acknowledge();
    }

    @Test
    void testConsumeEmailTask_TextEvent() {
        EmailPayload payload = EmailPayload.createTextEvent("user@example.com", "Hello Subject", "Body Content");

        emailConsumer.consumeEmailTask(payload, acknowledgment);

        verify(emailService).sendTextEmail("user@example.com", "Hello Subject", "Body Content");
        verify(acknowledgment).acknowledge();
    }

    @Test
    void testConsumeEmailTask_UnknownType_StillAcknowledges() {
        EmailPayload payload = new EmailPayload("UNKNOWN", "user@example.com", null, null, null, null);

        emailConsumer.consumeEmailTask(payload, acknowledgment);

        verify(emailService, never()).sendOtpEmail(any(), any(), any());
        verify(emailService, never()).sendTextEmail(any(), any(), any());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void testConsumeEmailTask_DuplicateEvent_SkippedAndAcknowledged() {
        EmailPayload payload = EmailPayload.createOtpEvent("user@example.com", "John", "123456",
                "register:user@example.com");
        when(dedupService.executeOnce(eq("email"), eq(payload.eventId()), any(Duration.class), any(ConsumerDeduplicationService.EventAction.class)))
                .thenReturn(false);

        emailConsumer.consumeEmailTask(payload, acknowledgment);

        verify(emailService, never()).sendOtpEmail(any(), any(), any());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void testConsumeEmailTask_EmailServiceThrowsException_DoesNotAcknowledge() {
        EmailPayload payload = EmailPayload.createOtpEvent("user@example.com", "John", "123456",
                "register:user@example.com");
        doThrow(new RuntimeException("Mail server down"))
                .when(emailService).sendOtpEmail("user@example.com", "John", "123456");

        assertThrows(RuntimeException.class, () -> emailConsumer.consumeEmailTask(payload, acknowledgment));
        verify(acknowledgment, never()).acknowledge();
        verify(dedupService).executeOnce(eq("email"),
                eq(payload.eventId()),
                any(Duration.class),
                any(ConsumerDeduplicationService.EventAction.class));
    }

    @Test
    void testConsumeEmailTask_NullPayload_AcknowledgesAndDoesNotThrowNpe() {
        assertDoesNotThrow(() -> emailConsumer.consumeEmailTask(null, acknowledgment));

        verify(acknowledgment).acknowledge();
        verify(emailService, never()).sendOtpEmail(any(), any(), any());
        verify(emailService, never()).sendTextEmail(any(), any(), any());
    }

    @Test
    void testConsumeEmailTask_MalformedPayload_BlankRecipient_Acknowledges() {
        EmailPayload payload = EmailPayload.createOtpEvent("   ", "John", "123456");

        assertDoesNotThrow(() -> emailConsumer.consumeEmailTask(payload, acknowledgment));

        verify(acknowledgment).acknowledge();
        verify(emailService, never()).sendOtpEmail(any(), any(), any());
        verify(emailService, never()).sendTextEmail(any(), any(), any());
    }

    @Test
    void testConsumeEmailTask_MalformedPayload_NullRecipient_Acknowledges() {
        EmailPayload payload = EmailPayload.createOtpEvent(null, "John", "123456");

        assertDoesNotThrow(() -> emailConsumer.consumeEmailTask(payload, acknowledgment));

        verify(acknowledgment).acknowledge();
        verify(emailService, never()).sendOtpEmail(any(), any(), any());
        verify(emailService, never()).sendTextEmail(any(), any(), any());
    }

    @Test
    void testConsumeEmailTask_NullPayload_NullAcknowledgment_DoesNotThrowNpe() {
        assertDoesNotThrow(() -> emailConsumer.consumeEmailTask(null, null));
    }

    @Test
    void inactiveOtpIsSkippedAndAcknowledged() {
        EmailPayload payload = EmailPayload.createOtpEvent("user@example.com", "John", "123456",
                "otp:PASSWORD_RESET:John");
        when(otpValidationService.isCurrent(payload)).thenReturn(false);

        emailConsumer.consumeEmailTask(payload, acknowledgment);

        verify(emailService, never()).sendOtpEmail(any(), any(), any());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void unavailableOtpStoreDoesNotSendOrAcknowledge() {
        EmailPayload payload = EmailPayload.createOtpEvent("user@example.com", "John", "123456",
                "otp:PASSWORD_RESET:John");
        var failure = new DataAccessResourceFailureException("Redis unavailable");
        when(otpValidationService.isCurrent(payload)).thenThrow(failure);

        assertSame(failure,
                assertThrows(RuntimeException.class, () -> emailConsumer.consumeEmailTask(payload, acknowledgment)));

        verify(emailService, never()).sendOtpEmail(any(), any(), any());
        verify(acknowledgment, never()).acknowledge();
    }

    @Test
    void otpIsRecheckedBeforeRetryingAFailedSmtpDelivery() {
        EmailPayload payload = EmailPayload.createOtpEvent("user@example.com", "John", "123456",
                "otp:PASSWORD_RESET:John");
        when(otpValidationService.isCurrent(payload)).thenReturn(true, false);
        doThrow(new MailSendException("SMTP unavailable"))
                .when(emailService).sendOtpEmail(payload.to(), payload.name(), payload.otp());

        assertThrows(MailSendException.class,
                () -> emailConsumer.consumeEmailTask(payload, acknowledgment));
        verify(acknowledgment, never()).acknowledge();

        emailConsumer.consumeEmailTask(payload, acknowledgment);

        verify(emailService, times(1)).sendOtpEmail(payload.to(), payload.name(), payload.otp());
        verify(acknowledgment).acknowledge();
    }

    @Test
    void testConsumeEmailTask_MalformedPayload_NullAcknowledgment_DoesNotThrowNpe() {
        EmailPayload payload = EmailPayload.createOtpEvent(null, "John", "123456");
        assertDoesNotThrow(() -> emailConsumer.consumeEmailTask(payload, null));
    }

}
