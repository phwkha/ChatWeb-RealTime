package com.web.backend.kafka.consumer;

import static org.mockito.ArgumentMatchers.nullable;
import java.time.Duration;
import com.web.backend.exception.custom.MessageProcessingException;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.messaging.simp.SimpMessagingTemplate;

import com.web.backend.common.ActionType;
import com.web.backend.common.MessageType;
import com.web.backend.common.NotificationsType;
import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.response.ChatMessageResponse;
import com.web.backend.controller.response.SocketNotificationResponse;
import com.web.backend.kafka.avro.ChatMessageAvro;
import com.web.backend.mapper.MessageMapper;
import com.web.backend.service.ConsumerDeduplicationService;
import com.web.backend.service.WebSocketRoutingService;

@ExtendWith(MockitoExtension.class)
class ChatConsumerTest {

        @Mock
        private SimpMessagingTemplate simpMessagingTemplate;

        @Mock
        private MessageMapper messageMapper;

        @Mock
        private WebSocketRoutingService webSocketRoutingService;

        @Mock
        private ConsumerDeduplicationService dedupService;

        @InjectMocks
        private ChatConsumer chatConsumer;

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
        void testListenChatMessages_CreateAction_RoutesToQueueMessages() throws Exception {
                ChatMessageAvro message = new ChatMessageAvro();
                message.setId("msg1");
                message.setEventId("event-1");
                message.setSender("userA");
                message.setRecipient("userB");
                message.setContent("Hello World");
                message.setActionType(ActionType.CREATE.name());

                ChatMessageResponse response = ChatMessageResponse.builder()
                                .id("msg1")
                                .sender("userA")
                                .recipient("userB")
                                .content("Hello World")
                                .build();

                when(messageMapper.avroToResponse(message)).thenReturn(response);

                chatConsumer.listenChatMessages(message, "conv_key");

                verify(webSocketRoutingService).routeMessage("userB", "/queue/messages", response);
                verify(webSocketRoutingService).routeMessage("userA", "/queue/messages", response);
        }

        @Test
        void testListenChatMessages_CreateAction_Typing_RoutesOnlyToRecipient() throws Exception {
                ChatMessageAvro message = new ChatMessageAvro();
                message.setId("msg1");
                message.setEventId("event-1");
                message.setSender("userA");
                message.setRecipient("userB");
                message.setContent("typing");
                message.setActionType(ActionType.CREATE.name());

                ChatMessageResponse response = ChatMessageResponse.builder()
                                .id("msg1")
                                .sender("userA")
                                .recipient("userB")
                                .content("typing")
                                .messageType(MessageType.TYPING)
                                .build();

                when(messageMapper.avroToResponse(message)).thenReturn(response);

                chatConsumer.listenChatMessages(message, "conv_key");

                verify(webSocketRoutingService).routeMessage("userB", "/queue/messages", response);
                verify(webSocketRoutingService, never()).routeMessage(eq("userA"), eq("/queue/messages"), any());
        }

        @Test
        void testListenChatMessages_NullAction_DefaultsToCreateAndRoutesToQueueMessages() throws Exception {
                ChatMessageAvro message = new ChatMessageAvro();
                message.setId("msg1");
                message.setEventId("event-1");
                message.setSender("userA");
                message.setRecipient("userB");
                message.setContent("Hello World");
                message.setActionType(null);

                ChatMessageResponse response = ChatMessageResponse.builder()
                                .id("msg1")
                                .sender("userA")
                                .recipient("userB")
                                .content("Hello World")
                                .build();

                when(messageMapper.avroToResponse(message)).thenReturn(response);

                chatConsumer.listenChatMessages(message, "conv_key");

                verify(webSocketRoutingService).routeMessage("userB", "/queue/messages", response);
                verify(webSocketRoutingService).routeMessage("userA", "/queue/messages", response);
        }

        @Test
        void testListenChatMessages_EditAction_RoutesToQueueNotifications() throws Exception {
                ChatMessageAvro message = new ChatMessageAvro();
                message.setId("msg1");
                message.setEventId("event-1");
                message.setSender("userA");
                message.setRecipient("userB");
                message.setContent("Edited Content");
                message.setActionType(ActionType.EDIT.name());
                message.setActionBy("userA");

                ChatMessageResponse response = ChatMessageResponse.builder()
                                .id("msg1")
                                .sender("userA")
                                .recipient("userB")
                                .content("Edited Content")
                                .isEdited(true)
                                .build();

                when(messageMapper.avroToResponse(message)).thenReturn(response);

                chatConsumer.listenChatMessages(message, "conv_key");

                verify(webSocketRoutingService).routeMessage(eq("userB"), eq("/queue/notifications"),
                                argThat((SocketNotificationResponse<?> notif) -> notif
                                                .getType() == NotificationsType.EDIT_MESSAGE
                                                && "userA".equals(notif.getRelatedUsername())));
                verify(webSocketRoutingService, never()).routeMessage(eq("userA"), anyString(), any());
        }

        @Test
        void testListenChatMessages_RevokeAction_RoutesToQueueNotifications() throws Exception {
                ChatMessageAvro message = new ChatMessageAvro();
                message.setId("msg1");
                message.setEventId("event-1");
                message.setSender("userA");
                message.setRecipient("userB");
                message.setContent("");
                message.setActionType(ActionType.REVOKE.name());
                message.setActionBy("userA");

                ChatMessageResponse response = ChatMessageResponse.builder()
                                .id("msg1")
                                .sender("userA")
                                .recipient("userB")
                                .isDeleted(true)
                                .build();

                when(messageMapper.avroToResponse(message)).thenReturn(response);

                chatConsumer.listenChatMessages(message, "conv_key");

                verify(webSocketRoutingService).routeMessage(eq("userB"), eq("/queue/notifications"),
                                argThat((SocketNotificationResponse<?> notif) -> notif
                                                .getType() == NotificationsType.REVOKE_MESSAGE
                                                && "userA".equals(notif.getRelatedUsername())));
                verify(webSocketRoutingService, never()).routeMessage(eq("userA"), anyString(), any());
        }

        @Test
        void testListenChatMessages_ReactAction_RoutesToQueueNotifications() throws Exception {
                ChatMessageAvro message = new ChatMessageAvro();
                message.setId("msg1");
                message.setEventId("event-1");
                message.setSender("userA");
                message.setRecipient("userB");
                message.setActionType(ActionType.REACT.name());
                message.setActionBy("userB");
                message.setNotificationId(999L);

                ChatMessageResponse response = ChatMessageResponse.builder()
                                .id("msg1")
                                .sender("userA")
                                .recipient("userB")
                                .isReacted(true)
                                .build();

                when(messageMapper.avroToResponse(message)).thenReturn(response);

                chatConsumer.listenChatMessages(message, "conv_key");

                org.junit.jupiter.api.Assertions.assertEquals(999L, response.getNotificationId());

                verify(webSocketRoutingService).routeMessage(eq("userA"), eq("/queue/notifications"),
                                argThat((SocketNotificationResponse<?> notif) -> notif
                                                .getType() == NotificationsType.REACT_MESSAGE
                                                && Long.valueOf(999L).equals(notif.getId())
                                                && Long.valueOf(999L).equals(notif.getNotificationId())
                                                && "userB".equals(notif.getRelatedUsername())));
                verify(webSocketRoutingService, never()).routeMessage(eq("userB"), anyString(), any());
        }

        @Test
        void testListenChatMessages_NullActionBy_DefaultsToSender() throws Exception {
                ChatMessageAvro message = new ChatMessageAvro();
                message.setId("msg1");
                message.setEventId("event-1");
                message.setSender("userA");
                message.setRecipient("userB");
                message.setContent("Edited Content");
                message.setActionType(ActionType.EDIT.name());
                message.setActionBy(null);

                ChatMessageResponse response = ChatMessageResponse.builder()
                                .id("msg1")
                                .sender("userA")
                                .recipient("userB")
                                .content("Edited Content")
                                .isEdited(true)
                                .build();

                when(messageMapper.avroToResponse(message)).thenReturn(response);

                chatConsumer.listenChatMessages(message, "conv_key");

                verify(webSocketRoutingService).routeMessage(eq("userB"), eq("/queue/notifications"),
                                argThat((SocketNotificationResponse<?> notif) -> notif
                                                .getType() == NotificationsType.EDIT_MESSAGE
                                                && "userA".equals(notif.getRelatedUsername())));
                verify(webSocketRoutingService, never()).routeMessage(eq("userA"), anyString(), any());
        }

        @Test
        void testListenChatMessages_DuplicateMessage_Skipped() throws Exception {
                ChatMessageAvro message = new ChatMessageAvro();
                message.setId("msg1");
                message.setEventId("event-1");
                message.setActionType(ActionType.CREATE.name());

                when(dedupService.executeOnce(eq("chat_push"), eq("event-1"), any(Duration.class), any(ConsumerDeduplicationService.EventAction.class)))
                                .thenReturn(false);

                chatConsumer.listenChatMessages(message, "conv_key");

                verify(webSocketRoutingService, never()).routeMessage(anyString(), anyString(), any());
        }

        @Test
        void testListenChatMessages_RoutingException_PropagatesForRetry() throws Exception {
                ChatMessageAvro message = new ChatMessageAvro();
                message.setId("msg1");
                message.setEventId("event-1");
                message.setSender("userA");
                message.setRecipient("userB");
                message.setActionType(ActionType.CREATE.name());

                ChatMessageResponse response = ChatMessageResponse.builder()
                                .id("msg1")
                                .sender("userA")
                                .recipient("userB")
                                .build();

                when(messageMapper.avroToResponse(message)).thenReturn(response);
                doThrow(new RuntimeException("Simulated WS error"))
                                .when(webSocketRoutingService).routeMessage(eq("userB"), eq("/queue/messages"), any());

                assertThrows(MessageProcessingException.class,
                                () -> chatConsumer.listenChatMessages(message, "conv_key"));

                verify(dedupService).executeOnce(eq("chat_push"), eq("event-1"),
                        any(Duration.class), any(ConsumerDeduplicationService.EventAction.class));
        }
}
