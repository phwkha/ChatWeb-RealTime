package com.web.backend.kafka.producer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import com.web.backend.kafka.avro.ChatMessageAvro;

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

    private ChatMessageAvro editEvent() {
        ChatMessageAvro event = new ChatMessageAvro();
        event.setId("message-1");
        event.setConversationId("alice_bob");
        event.setActionType("EDIT");
        return event;
    }
}
