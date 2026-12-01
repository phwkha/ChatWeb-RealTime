package com.web.backend.kafka.consumer;

import java.time.Duration;

import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.retry.annotation.Backoff;
import org.springframework.kafka.retrytopic.DltStrategy;
import org.springframework.kafka.retrytopic.SameIntervalTopicReuseStrategy;
import com.web.backend.kafka.payload.EmailPayload;

import org.springframework.stereotype.Component;

import com.web.backend.service.ConsumerDeduplicationService;
import com.web.backend.service.EmailService;
import com.web.backend.service.EmailOtpValidationService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@RequiredArgsConstructor
@Slf4j(topic = "EMAIL-KAFKA-CONSUMER")
public class EmailConsumer {

    private final EmailService emailService;
    private final ConsumerDeduplicationService dedupService;
    private final EmailOtpValidationService otpValidationService;

    private static final String CONSUMER_NAME = "email";
    private static final Duration DEDUP_TTL = Duration.ofHours(24);

    private static final String OTP_STRING = "OTP";

    private static final String TEXT_STRING = "TEXT";

    @RetryableTopic(
            attempts = "10",
            backoff = @Backoff(delay = 30000),
            sameIntervalTopicReuseStrategy = SameIntervalTopicReuseStrategy.SINGLE_TOPIC,
            dltStrategy = DltStrategy.NO_DLT,
            autoCreateTopics = "true",
            kafkaTemplate = "kafkaTemplate",
            numPartitions = "3",
            replicationFactor = "2")
    @KafkaListener(topics = "${spring.kafka.topic.email.email-topic}", groupId = "${spring.kafka.topic.email.group-id}", containerFactory = "emailKafkaListenerContainerFactory")
    public void consumeEmailTask(EmailPayload emailEvent, Acknowledgment ack) {
        if (emailEvent == null || emailEvent.to() == null || emailEvent.to().isBlank()
                || (!OTP_STRING.equals(emailEvent.type()) && !TEXT_STRING.equals(emailEvent.type()))) {
            if (ack != null)
                ack.acknowledge();
            return;
        }

        String eventId = emailEvent.eventId();

        log.debug("Consumed email task: type='{}', recipient='{}'", emailEvent.type(), emailEvent.to());

        dedupService.executeOnce(CONSUMER_NAME, eventId, DEDUP_TTL, () -> {
            if (OTP_STRING.equals(emailEvent.type())) {
                if (!otpValidationService.isCurrent(emailEvent)) {
                    log.info("Skipped inactive OTP email task '{}'", eventId);
                    return;
                }
                emailService.sendOtpEmail(emailEvent.to(), emailEvent.name(), emailEvent.otp());
            } else if (TEXT_STRING.equals(emailEvent.type())) {
                emailService.sendTextEmail(emailEvent.to(), emailEvent.subject(), emailEvent.content());
            }
        });

        // Keep acknowledgement outside executeOnce: an offset failure must retain COMPLETED.
        if (ack != null)
            ack.acknowledge();
        log.debug("Email task '{}' processed or already completed", eventId);
    }
}
