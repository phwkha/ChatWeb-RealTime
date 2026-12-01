package com.web.backend.kafka.producer;

import com.web.backend.kafka.payload.EmailPayload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class EmailProducerTest {
    @Mock KafkaTemplate<String, Object> template;
    @InjectMocks EmailProducer producer;
    private CompletableFuture<SendResult<String, Object>> publication;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(producer, "emailTopic", "email-messages");
        publication = new CompletableFuture<>();
        when(template.send(eq("email-messages"), any(EmailPayload.class))).thenReturn(publication);
    }

    @Test
    void otpTaskIncludesTheAuthoritativeRedisKey() {
        var result = producer.sendOtpEmailTask("user@example.com", "user", "123456", "otp:PASSWORD_RESET:user");

        ArgumentCaptor<EmailPayload> sent = ArgumentCaptor.forClass(EmailPayload.class);
        verify(template).send(eq("email-messages"), sent.capture());
        assertThat(result).isSameAs(publication);
        assertThat(sent.getValue().otpRedisKey()).isEqualTo("otp:PASSWORD_RESET:user");
        assertThat(sent.getValue().otp()).isEqualTo("123456");
        assertThat(sent.getValue().type()).isEqualTo("OTP");
        assertThat(sent.getValue().eventId()).isNotBlank();
    }

    @Test
    void ordinaryMailDoesNotNeedOtpContext() {
        var result = producer.sendTextEmailTask("user@example.com", "Subject", "Content");

        ArgumentCaptor<EmailPayload> sent = ArgumentCaptor.forClass(EmailPayload.class);
        verify(template).send(eq("email-messages"), sent.capture());
        assertThat(result).isSameAs(publication);
        assertThat(sent.getValue().type()).isEqualTo("TEXT");
        assertThat(sent.getValue().subject()).isEqualTo("Subject");
        assertThat(sent.getValue().content()).isEqualTo("Content");
        assertThat(sent.getValue().otpRedisKey()).isNull();
    }

}
