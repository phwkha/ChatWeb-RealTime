package com.web.backend.kafka.producer;

import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import com.web.backend.kafka.payload.EmailPayload;

import org.springframework.beans.factory.annotation.Value;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import org.springframework.kafka.support.SendResult;

@Component
@RequiredArgsConstructor
@Slf4j(topic = "EMAIL-KAFKA-PRODUCER")
public class EmailProducer {

    private final KafkaTemplate<String, Object> kafkaTemplate;

    @Value("${spring.kafka.topic.email.email-topic}")
    private String emailTopic;

    public CompletableFuture<SendResult<String, Object>> sendOtpEmailTask(
            String to, String name, String otp, String otpRedisKey) {

        EmailPayload event = EmailPayload.createOtpEvent(to, name, otp, otpRedisKey);

        CompletableFuture<SendResult<String, Object>> future = kafkaTemplate.send(Objects.requireNonNull(emailTopic),
                event);

        future.whenComplete((result, ex) -> {
            if (ex != null) {
                log.error("Failed to publish OTP email task '{}': {}",
                        event.eventId(), ex.getClass().getSimpleName());
            } else {
                log.debug("Published OTP email task '{}' [offset={}]",
                        event.eventId(),
                        result.getRecordMetadata().offset());
            }
        });

        return future;
    }

    public CompletableFuture<SendResult<String, Object>> sendTextEmailTask(
            String to, String subject, String content) {

        EmailPayload event = EmailPayload.createTextEvent(to, subject, content);

        CompletableFuture<SendResult<String, Object>> future = kafkaTemplate.send(Objects.requireNonNull(emailTopic),
                event);

        future.whenComplete((result, ex) -> {
            if (ex != null) {
                log.error("Failed to publish text email task '{}': {}",
                        event.eventId(), ex.getClass().getSimpleName());
            } else {
                log.debug("Published text email task '{}' [offset={}]",
                        event.eventId(),
                        result.getRecordMetadata().offset());
            }
        });

        return future;
    }

}
