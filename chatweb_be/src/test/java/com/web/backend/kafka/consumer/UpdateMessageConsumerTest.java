package com.web.backend.kafka.consumer;

import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.mockito.ArgumentMatchers.nullable;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.time.Duration;
import com.web.backend.exception.custom.MessageProcessingException;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Instant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.ResourceBundleMessageSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.web.backend.common.UpdateMessageType;
import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.response.SocketNotificationResponse;
import com.web.backend.controller.response.ReadReceiptResponse;
import com.web.backend.kafka.payload.UpdateMessagePayload;
import com.web.backend.service.ConsumerDeduplicationService;
import com.web.backend.service.WebSocketRoutingService;

@ExtendWith(MockitoExtension.class)
class UpdateMessageConsumerTest {

    @Mock
    private WebSocketRoutingService webSocketRoutingService;
    @Mock
    private ObjectMapper objectMapper;
    @Mock
    private ConsumerDeduplicationService dedupService;

    @InjectMocks
    private UpdateMessageConsumer updateMessageConsumer;

    @BeforeEach
    void setUp() {
        ResourceBundleMessageSource messageSource = mock(ResourceBundleMessageSource.class);
        lenient().when(messageSource.getMessage(anyString(), any(), any())).thenReturn("Mocked Notification");
        Translator.setStaticMessageSource(messageSource);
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
    void testHandleMessageUpdates_NullEvent() {
        updateMessageConsumer.handleMessageUpdates(null);
        verify(webSocketRoutingService, never()).routeMessageToSession(any(), any(), any());
    }

    @Test
    void testHandleMessageUpdates_Status() throws Exception {
        ReadReceiptResponse data = ReadReceiptResponse.builder()
                .conversationId("sender1_recipient1")
                .reader("recipient1")
                .sender("sender1")
                .readTimestamp(Instant.now())
                .build();

        UpdateMessagePayload payload = UpdateMessagePayload.builder()
                .type(UpdateMessageType.STATUS)
                .relatedUsername("recipient1")
                .updateEvent(data)
                .build();

        updateMessageConsumer.handleMessageUpdates(payload);

        verify(webSocketRoutingService).routeMessage(eq("sender1"), eq("/queue/notifications"),
                ArgumentMatchers.<SocketNotificationResponse<?>>any());
        verify(webSocketRoutingService, never()).routeMessage(eq("recipient1"), eq("/queue/notifications"),
                ArgumentMatchers.<SocketNotificationResponse<?>>any());
    }

    @Test
    void testHandleMessageUpdates_DuplicateEvent_Skipped() throws Exception {
        ReadReceiptResponse data = ReadReceiptResponse.builder()
                .conversationId("sender1_recipient1")
                .reader("recipient1")
                .sender("sender1")
                .readTimestamp(Instant.now())
                .build();

        UpdateMessagePayload payload = UpdateMessagePayload.builder()
                .type(UpdateMessageType.STATUS)
                .relatedUsername("recipient1")
                .updateEvent(data)
                .build();

        when(dedupService.executeOnce(eq("message_push_update"), eq(payload.eventId()), any(Duration.class), any(ConsumerDeduplicationService.EventAction.class)))
                .thenReturn(false);

        updateMessageConsumer.handleMessageUpdates(payload);

        verify(webSocketRoutingService, never()).routeMessage(any(), any(), any());
    }

    @Test
    void testHandleMessageUpdates_RoutingException_PropagatesForRetry() throws Exception {
        ReadReceiptResponse data = ReadReceiptResponse.builder()
                .conversationId("sender1_recipient1")
                .reader("recipient1")
                .sender("sender1")
                .readTimestamp(Instant.now())
                .build();

        UpdateMessagePayload payload = UpdateMessagePayload.builder()
                .type(UpdateMessageType.STATUS)
                .relatedUsername("recipient1")
                .updateEvent(data)
                .build();

        doThrow(new RuntimeException("Simulated WS error"))
                .when(webSocketRoutingService).routeMessage(eq("sender1"), eq("/queue/notifications"), any());

        assertThrows(
                MessageProcessingException.class,
                () -> updateMessageConsumer.handleMessageUpdates(payload));

        verify(dedupService).executeOnce(eq("message_push_update"), eq(payload.eventId()),
                any(Duration.class), any(ConsumerDeduplicationService.EventAction.class));
    }
}
