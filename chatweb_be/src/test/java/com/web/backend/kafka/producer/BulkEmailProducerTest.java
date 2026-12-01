package com.web.backend.kafka.producer;

import com.web.backend.kafka.payload.BulkEmailPayload;
import com.web.backend.kafka.payload.EmailPayload;
import java.util.concurrent.CompletableFuture;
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
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BulkEmailProducerTest {
    @Mock KafkaTemplate<String, Object> template;
    @InjectMocks BulkEmailProducer producer;
    private CompletableFuture<SendResult<String, Object>> publication;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(producer, "broadcastTopic", "email-broadcast-requests");
        ReflectionTestUtils.setField(producer, "bulkTopic", "email-bulk-messages");
        publication = new CompletableFuture<>();
    }

    @Test
    void broadcastRequestHasAnIdAndContinuationUsesTheSamePartitionKey() {
        when(template.send(eq("email-broadcast-requests"), anyString(), any(BulkEmailPayload.class)))
                .thenReturn(publication);
        assertThat(producer.sendBroadcastEmailTask("Notice", "Body")).isSameAs(publication).isNotDone();
        var sent = ArgumentCaptor.forClass(BulkEmailPayload.class);
        verify(template).send(eq("email-broadcast-requests"), anyString(), sent.capture());
        var event = sent.getValue();
        assertThat(event.broadcastId()).isNotBlank();
        assertThat(event.subject()).isEqualTo("Notice");
        assertThat(event.content()).isEqualTo("Body");
        assertThat(event.afterUserId()).isZero();
        assertThat(event.upperUserId()).isNull();
        var continuation = event.nextPage(200, 500);
        producer.sendBroadcastEmailTask(continuation);
        verify(template).send("email-broadcast-requests", event.broadcastId(), continuation);
    }

    @Test
    void bulkMailUsesTheStableEventIdAndRetainsPublicationFailures() {
        var event = new EmailPayload("broadcast:42", "TEXT", "user@example.com", null, null, "Notice", "Body");
        when(template.send("email-bulk-messages", event.eventId(), event)).thenReturn(publication);
        assertThat(producer.sendBulkTextEmailTask(event)).isSameAs(publication);
        var failure = new IllegalStateException("Kafka unavailable");
        publication.completeExceptionally(failure);
        assertThatThrownBy(publication::join).hasRootCause(failure);
    }
}
