package com.web.backend.kafka.producer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import com.web.backend.kafka.avro.ChatMessageAvro;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

@ExtendWith(MockitoExtension.class)
class ChatProducerTest {

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;
    @Mock
    private KafkaTemplate<String, ChatMessageAvro> avroChatKafkaTemplate;

    private ChatProducer producer;
    private CompletableFuture<SendResult<String, ChatMessageAvro>> publication;

    @BeforeEach
    void setUp() {
        producer = new ChatProducer(kafkaTemplate, avroChatKafkaTemplate);
        ReflectionTestUtils.setField(producer, "chatTopic", "chat-messages");
        publication = new CompletableFuture<>();
        when(avroChatKafkaTemplate.send(anyString(), anyString(), any(ChatMessageAvro.class)))
                .thenReturn(publication);
    }

    @Test
    void distinctEditsOnOneMessageGetDistinctEventIds() {
        ChatMessageAvro first = editEvent();
        ChatMessageAvro second = editEvent();

        assertThat(producer.sendChatMessage(first)).isSameAs(publication);
        producer.sendChatMessage(second);

        assertThat(first.getEventId()).isNotBlank();
        assertThat(second.getEventId()).isNotBlank().isNotEqualTo(first.getEventId());
    }

    @Test
    void republishingTheSameEventPreservesItsIdentity() {
        ChatMessageAvro event = editEvent();
        producer.sendChatMessage(event);
        String originalId = event.getEventId();

        producer.sendChatMessage(event);

        assertThat(event.getEventId()).isEqualTo(originalId);
    }

    @Test
    void explicitIdentityIsPreservedAndBlankIdentityIsReplaced() {
        ChatMessageAvro explicit = editEvent();
        explicit.setEventId("existing-event-id");
        ChatMessageAvro blank = editEvent();
        blank.setEventId(" ");

        producer.sendChatMessage(explicit);
        producer.sendChatMessage(blank);

        assertThat(explicit.getEventId()).isEqualTo("existing-event-id");
        assertThat(blank.getEventId()).isNotBlank();
    }

    @Test
    void failedPublicationLogsItsIdentityOnceAndPreservesTheFailureForTheCaller() {
        Logger logger = (Logger) LoggerFactory.getLogger("CHAT-KAFKA-PRODUCER");
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        logger.addAppender(events);
        try {
            ChatMessageAvro event = editEvent();
            CompletableFuture<SendResult<String, ChatMessageAvro>> result = producer.sendChatMessage(event);
            var unavailable = new IllegalStateException("Kafka unavailable");

            publication.completeExceptionally(unavailable);

            assertThat(result).isSameAs(publication);
            assertThatThrownBy(result::join).hasCause(unavailable);
            assertThat(events.list).singleElement().satisfies(log -> {
                assertThat(log.getLevel()).isEqualTo(Level.ERROR);
                assertThat(log.getFormattedMessage()).contains("chat-messages", "message-1", "EDIT", event.getEventId());
                assertThat(log.getThrowableProxy().getMessage()).isEqualTo("Kafka unavailable");
            });
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void successfulPublicationReturnsTheOriginalKafkaResultWithoutReadingItsMetadata() {
        @SuppressWarnings("unchecked")
        SendResult<String, ChatMessageAvro> sendResult = mock(SendResult.class);
        CompletableFuture<SendResult<String, ChatMessageAvro>> result = producer.sendChatMessage(editEvent());

        publication.complete(sendResult);

        assertThat(result).isSameAs(publication);
        assertThat(result.join()).isSameAs(sendResult);
        verifyNoInteractions(sendResult);
    }

    private ChatMessageAvro editEvent() {
        ChatMessageAvro event = new ChatMessageAvro();
        event.setId("message-1");
        event.setConversationId("alice_bob");
        event.setActionType("EDIT");
        return event;
    }
}
