package com.web.backend.kafka.consumer;

import com.web.backend.common.UserStatus;
import com.web.backend.controller.request.EmailRequest;
import com.web.backend.exception.custom.MessageProcessingException;
import com.web.backend.kafka.payload.BulkEmailPayload;
import com.web.backend.kafka.payload.EmailPayload;
import com.web.backend.kafka.producer.BulkEmailProducer;
import com.web.backend.repository.UserRepository;
import com.web.backend.service.BulkEmailRateLimiter;
import com.web.backend.service.ConsumerDeduplicationService;
import com.web.backend.service.EmailService;
import jakarta.annotation.PostConstruct;
import jakarta.validation.Validator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.kafka.retrytopic.DltStrategy;
import org.springframework.kafka.retrytopic.SameIntervalTopicReuseStrategy;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.retry.annotation.Backoff;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
@RequiredArgsConstructor
public class BulkEmailConsumer {
    private static final String DELIVERY_CONSUMER_NAME_STRING = "email_bulk_send";
    private static final String DISPATCH_CONSUMER_NAME_STRING = "email_broadcast";
    private static final String TO_STRING = "to";
    private static final String TEXT_STRING = "TEXT";
    private static final String DELIMITER_STRING = ":";
    private static final String INVALID_CONFIG_STRING = "Invalid bulk email batch size or publish timeout";
    private static final String PUBLISH_TIMEOUT_STRING = "Bulk email publication timed out";
    private static final Duration DEDUP_TTL = Duration.ofHours(24);
    private final EmailService emailService;
    private final ConsumerDeduplicationService dedup;
    private final BulkEmailRateLimiter rateLimiter;
    private final UserRepository users;
    private final BulkEmailProducer producer;
    private final Validator validator;

    @Value("${app.email.bulk.batch-size}")
    private int batchSize;

    @Value("${app.email.bulk.publish-timeout}")
    private Duration publishTimeout;

    @PostConstruct
    void validateConfiguration() {
        if (batchSize < 1 || batchSize > 500 || publishTimeout == null || publishTimeout.toMillis() < 1
                || publishTimeout.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new MessageProcessingException(INVALID_CONFIG_STRING);
        }
    }

    @RetryableTopic(attempts = "10", backoff = @Backoff(delay = 30000), sameIntervalTopicReuseStrategy = SameIntervalTopicReuseStrategy.SINGLE_TOPIC, dltStrategy = DltStrategy.NO_DLT, autoCreateTopics = "true", kafkaTemplate = "kafkaTemplate", numPartitions = "3", replicationFactor = "2")
    @KafkaListener(topics = "${spring.kafka.topic.email.broadcast-topic}", groupId = "${spring.kafka.topic.email.broadcast-group-id}", containerFactory = "bulkEmailKafkaListenerContainerFactory", concurrency = "1")
    public void consumeBroadcastTask(BulkEmailPayload event, Acknowledgment ack) {
        if (event == null || !StringUtils.hasText(event.broadcastId()) || !StringUtils.hasText(event.subject())
                || !StringUtils.hasText(event.content()) || event.afterUserId() < 0
                || (event.upperUserId() == null && event.afterUserId() != 0)
                || (event.upperUserId() != null && event.upperUserId() < event.afterUserId())) {
            if (ack != null)
                ack.acknowledge();
            return;
        }
        String pageId = event.broadcastId() + DELIMITER_STRING + event.afterUserId();
        dedup.executeOnce(DISPATCH_CONSUMER_NAME_STRING, pageId, DEDUP_TTL, () -> dispatchPage(event));
        if (ack != null)
            ack.acknowledge();
    }

    @RetryableTopic(attempts = "10", backoff = @Backoff(delay = 30000), sameIntervalTopicReuseStrategy = SameIntervalTopicReuseStrategy.SINGLE_TOPIC, dltStrategy = DltStrategy.NO_DLT, autoCreateTopics = "true", kafkaTemplate = "kafkaTemplate", numPartitions = "6", replicationFactor = "2")
    @KafkaListener(topics = "${spring.kafka.topic.email.bulk-topic}", groupId = "${spring.kafka.topic.email.bulk-group-id}", containerFactory = "bulkEmailKafkaListenerContainerFactory", concurrency = "2")
    public void consumeEmailTask(EmailPayload event, Acknowledgment ack) {
        if (event == null || !TEXT_STRING.equals(event.type()) || !StringUtils.hasText(event.eventId())
                || !StringUtils.hasText(event.to()) || !StringUtils.hasText(event.subject())
                || !StringUtils.hasText(event.content())) {
            if (ack != null)
                ack.acknowledge();
            return;
        }
        dedup.executeOnce(DELIVERY_CONSUMER_NAME_STRING, event.eventId(), DEDUP_TTL, () -> {
            rateLimiter.awaitPermit();
            emailService.sendTextEmail(event.to(), event.subject(), event.content());
        });
        if (ack != null)
            ack.acknowledge();
    }

    private void dispatchPage(BulkEmailPayload event)
            throws ExecutionException, InterruptedException, TimeoutException {
        long deadline = System.nanoTime() + publishTimeout.toNanos();
        long upperId = event.upperUserId() == null ? users.findMaxUserId() : event.upperUserId();
        var recipients = users.findEmailRecipients(event.afterUserId(), upperId, UserStatus.ACTIVE,
                PageRequest.of(0, batchSize));
        var publications = new ArrayList<CompletableFuture<?>>();
        for (var recipient : recipients) {
            if (System.nanoTime() >= deadline)
                throw new TimeoutException(PUBLISH_TIMEOUT_STRING);
            if (!validator.validateValue(EmailRequest.class, TO_STRING, recipient.email()).isEmpty())
                continue;
            String eventId = event.broadcastId() + DELIMITER_STRING + recipient.id();
            var mail = new EmailPayload(eventId, TEXT_STRING, recipient.email(), null, null,
                    event.subject(), event.content());
            publications.add(producer.sendBulkTextEmailTask(mail));
        }
        awaitPublication(CompletableFuture.allOf(publications.toArray(CompletableFuture[]::new)), deadline);
        if (recipients.size() == batchSize) {
            var nextPage = event.nextPage(recipients.getLast().id(), upperId);
            awaitPublication(producer.sendBroadcastEmailTask(nextPage), deadline);
        }
    }

    private void awaitPublication(CompletableFuture<?> publication, long deadline)
            throws ExecutionException, InterruptedException, TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0)
            throw new TimeoutException(PUBLISH_TIMEOUT_STRING);
        publication.get(remaining, TimeUnit.NANOSECONDS);
    }
}
