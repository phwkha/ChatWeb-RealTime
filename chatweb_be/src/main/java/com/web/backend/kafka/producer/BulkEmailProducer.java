package com.web.backend.kafka.producer;

import com.web.backend.kafka.payload.BulkEmailPayload;
import com.web.backend.kafka.payload.EmailPayload;
import java.util.concurrent.CompletableFuture;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j(topic = "BULK-EMAIL-PRODUCER")
public class BulkEmailProducer {
    private final KafkaTemplate<String, Object> kafkaTemplate;

    @Value("${spring.kafka.topic.email.broadcast-topic}")
    private String broadcastTopic;

    @Value("${spring.kafka.topic.email.bulk-topic}")
    private String bulkTopic;

    public CompletableFuture<SendResult<String, Object>> sendBroadcastEmailTask(String subject, String content) {
        return sendBroadcastEmailTask(BulkEmailPayload.create(subject, content));
    }

    public CompletableFuture<SendResult<String, Object>> sendBroadcastEmailTask(BulkEmailPayload event) {
        return publishBulkTask(broadcastTopic, event.broadcastId(), event);
    }

    public CompletableFuture<SendResult<String, Object>> sendBulkTextEmailTask(EmailPayload event) {
        return publishBulkTask(bulkTopic, event.eventId(), event);
    }

    private CompletableFuture<SendResult<String, Object>> publishBulkTask(String topic, String key, Object event) {
        var future = kafkaTemplate.send(topic, key, event);
        future.whenComplete((result, failure) -> {
            if (failure != null) {
                log.error("Failed to publish bulk email task '{}' to topic '{}': {}", key, topic,
                        failure.getClass().getSimpleName());
            }
        });
        return future;
    }
}
