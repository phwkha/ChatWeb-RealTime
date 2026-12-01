package com.web.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import com.web.backend.common.ActionType;
import com.web.backend.common.MessageStatus;
import com.web.backend.common.MessageType;
import com.web.backend.common.ReactionType;
import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.request.EditMessageRequest;
import com.web.backend.controller.request.ReactionRequest;
import com.web.backend.controller.request.RevokeMessageRequest;
import com.web.backend.exception.WebSocketErrorHandler;
import com.web.backend.exception.custom.AccessForbiddenException;
import com.web.backend.exception.custom.InvalidDataException;
import com.web.backend.exception.custom.ResourceNotFoundException;
import com.web.backend.exception.custom.SystemOverloadException;
import com.web.backend.exception.custom.TooManyRequestsException;
import com.web.backend.kafka.avro.ChatMessageAvro;
import com.web.backend.kafka.producer.ChatProducer;
import com.web.backend.mapper.MessageMapper;
import com.web.backend.model.mongodb.ChatMessage;
import com.web.backend.repository.MessageRepository;
import com.web.backend.repository.ReadReceiptRepository;
import com.web.backend.repository.SystemMessageRepository;
import com.web.backend.service.impl.ChatServiceImpl;

@ExtendWith(MockitoExtension.class)
class ChatWebSocketMutationTest {
    @Mock private MessageRepository messageRepository;
    @Mock private ReadReceiptRepository readReceiptRepository;
    @Mock private SystemMessageRepository systemMessageRepository;
    @Mock private FriendService friendService;
    @Mock private RedisTemplate<String, Object> redisTemplate;
    @Mock private MessageMapper messageMapper;
    @Mock private ChatProducer chatProducer;
    @Mock private WebSocketErrorHandler webSocketErrorHandler;
    @Mock private RateLimitingService rateLimitingService;
    @Mock private MessageModerationService moderationService;
    @Mock private HashOperations<String, Object, Object> hashOperations;
    @Mock private ValueOperations<String, Object> valueOperations;
    @InjectMocks private ChatServiceImpl service;
    private ChatMessage original;
    private final EditMessageRequest edit = new EditMessageRequest();
    private final RevokeMessageRequest revoke = new RevokeMessageRequest();
    private final ReactionRequest react = new ReactionRequest();

    @BeforeEach
    void setup() {
        ReflectionTestUtils.setField(service, "taskExecutor", (Executor) Runnable::run);
        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("i18n/messages");
        messages.setDefaultEncoding("UTF-8");
        Translator.setStaticMessageSource(messages);
        lenient().when(redisTemplate.opsForHash()).thenReturn(hashOperations);
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(rateLimitingService.isAllowed(anyString(), anyInt(), anyLong())).thenReturn(true);
        lenient().when(friendService.isFriend(anyString(), anyString())).thenReturn(true);
        original = new ChatMessage();
        original.setId("message");
        original.setConversationId("alice_bob");
        original.setSender("alice");
        original.setRecipient("bob");
        original.setMessageType(MessageType.CHAT);
        original.setTimestamp(Instant.now());
        original.setContent("original");
        original.setReactions(new HashMap<>(Map.of("bob", "LIKE")));
        lenient().when(messageRepository.findById("message")).thenReturn(Optional.of(original));
        lenient().when(chatProducer.sendChatMessage(any())).thenReturn(CompletableFuture.completedFuture(null));
        lenient().when(messageMapper.toAvro(any())).thenAnswer(inv -> {
            ChatMessage entity = inv.getArgument(0);
            ChatMessageAvro payload = new ChatMessageAvro();
            if (entity != null) {
                payload.setId(entity.getId());
                payload.setContent(entity.getContent());
                payload.setSender(entity.getSender());
                payload.setRecipient(entity.getRecipient());
                payload.setReactions(entity.getReactions());
                payload.setStatus(entity.getStatus() == null ? null : entity.getStatus().name());
                payload.setMessageType(entity.getMessageType() != null ? entity.getMessageType().name() : null);
                payload.setContentType(entity.getContentType() != null ? entity.getContentType().name() : null);
                payload.setTimestamp(entity.getTimestamp() != null ? entity.getTimestamp().toString() : null);
            }
            return payload;
        });

        edit.setMessageId("message"); edit.setRecipient("bob"); edit.setNewContent("edited");
        revoke.setMessageId("message"); revoke.setRecipient("bob");
        react.setMessageId("message"); react.setRecipient("bob"); react.setReactionType(ReactionType.HEART);
    }

    @ParameterizedTest
    @EnumSource(value = ActionType.class, names = {"EDIT", "REVOKE", "REACT"})
    void successfulPublishLeavesRealtimeDeliveryToTheConsumer(ActionType action) throws Exception {
        CompletableFuture<SendResult<String, ChatMessageAvro>> kafka = new CompletableFuture<>();
        when(chatProducer.sendChatMessage(any())).thenReturn(kafka);
        submit(action);
        verifyNoInteractions(webSocketErrorHandler);
        assertThat(original.getContent()).isEqualTo("original");
        assertThat(original.getReactions()).containsExactlyEntriesOf(Map.of("bob", "LIKE"));
        kafka.complete(null);
        verifyNoInteractions(webSocketErrorHandler);
        ArgumentCaptor<ChatMessageAvro> payload = ArgumentCaptor.forClass(ChatMessageAvro.class);
        verify(chatProducer).sendChatMessage(payload.capture());
        assertThat(payload.getValue().getActionType()).isEqualTo(action.name());
        assertThat(payload.getValue().getActionBy()).isEqualTo("alice");
        if (action == ActionType.EDIT) assertThat(payload.getValue().getIsEdited()).isTrue();
        if (action == ActionType.REVOKE) assertThat(payload.getValue().getIsDeleted()).isTrue();
        if (action == ActionType.REACT) assertThat(payload.getValue().getIsReacted()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = ActionType.class, names = {"EDIT", "REVOKE", "REACT"})
    void asynchronousFailureInvalidatesCacheAndReturnsTheOriginalRequestInTheError(ActionType action) {
        when(chatProducer.sendChatMessage(any())).thenReturn(CompletableFuture.failedFuture(new RuntimeException("Kafka down")));
        submit(action);
        verify(webSocketErrorHandler).handleChatError(eq("alice"), same(request(action)), anyString());
        verify(redisTemplate).delete(List.of("chat:recent:hash:alice_bob", "chat:recent:zset:alice_bob"));
    }

    @ParameterizedTest
    @EnumSource(value = ActionType.class, names = {"EDIT", "REVOKE", "REACT"})
    void synchronousFailureIsHandledLikeTheNewMessageFlow(ActionType action) {
        when(chatProducer.sendChatMessage(any())).thenThrow(new RuntimeException("send failed immediately"));
        assertThatExceptionOfType(SystemOverloadException.class)
                .isThrownBy(() -> submit(action))
                .satisfies(ex -> {
                    assertThat(ex.getRequestData()).isSameAs(request(action));
                    assertThat(ex.getCause()).hasMessage("send failed immediately");
                });
        verify(redisTemplate).delete(List.of("chat:recent:hash:alice_bob", "chat:recent:zset:alice_bob"));
        verifyNoInteractions(webSocketErrorHandler);
    }

    @ParameterizedTest
    @EnumSource(value = ActionType.class, names = {"EDIT", "REVOKE", "REACT"})
    void rateLimitErrorsPropagateLikeNewChatMessages(ActionType action) {
        when(rateLimitingService.isAllowed(anyString(), anyInt(), anyLong())).thenReturn(false);

        assertThatExceptionOfType(TooManyRequestsException.class)
                .isThrownBy(() -> submit(action))
                .satisfies(ex -> {
                    assertThat(ex.getMessageKey()).isEqualTo("error.auth.too_many_attempts");
                    assertThat(ex.getRetryAfterSeconds()).isEqualTo(60);
                });
        verify(rateLimitingService).isAllowed("ws_message_action:" + action.name() + ":alice",
                action == ActionType.REACT ? 30 : 20, 60);
        verifyNoInteractions(chatProducer, webSocketErrorHandler);
    }

    @Test
    void permissionErrorsPropagateWithTheOriginalRequest() {
        original.setSender("bob");

        assertThatExceptionOfType(AccessForbiddenException.class)
                .isThrownBy(() -> submit(ActionType.REVOKE))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(revoke));
        verifyNoInteractions(chatProducer, webSocketErrorHandler);
    }

    @Test
    void publishesCheckedEditWithTheOriginalRequestId() {
        edit.setRequestId("edit-123");
        when(moderationService.moderateText("edited", edit)).thenReturn(Optional.of("masked"));

        service.editMessage("alice", edit);

        ChatMessageAvro event = lastPublishedMessage();
        assertThat(event.getContent()).isEqualTo("masked");
        assertThat(event.getLocalId()).isEqualTo("edit-123");
        assertThat(original.getContent()).isEqualTo("original");
    }

    @Test
    void revocationDuringModerationPreventsTheEdit() {
        when(moderationService.moderateText("edited", edit)).thenAnswer(invocation -> {
            original.setDeleted(true);
            return Optional.of("masked");
        });

        assertThatExceptionOfType(InvalidDataException.class)
                .isThrownBy(() -> service.editMessage("alice", edit));
        verifyNoInteractions(chatProducer);
        verify(hashOperations, never()).put(any(), any(), any());
    }

    @Test
    void alreadyRevokedSocketCommandStillPublishes() throws Exception {
        original.setDeleted(true);
        CompletableFuture<SendResult<String, ChatMessageAvro>> kafka = new CompletableFuture<>();
        when(chatProducer.sendChatMessage(any())).thenReturn(kafka);
        submit(ActionType.REVOKE);
        verifyNoInteractions(webSocketErrorHandler);
        kafka.complete(null);
        assertThat(lastPublishedMessage().getIsDeleted()).isTrue();
        verifyNoInteractions(webSocketErrorHandler);
    }

    @ParameterizedTest
    @EnumSource(value = ActionType.class, names = {"EDIT", "REVOKE", "REACT"})
    void kafkaFailureCleanupRunsOnTheConfiguredExecutor(ActionType action) throws Exception {
        java.util.ArrayDeque<Runnable> tasks = new java.util.ArrayDeque<>();
        ReflectionTestUtils.setField(service, "taskExecutor", (Executor) tasks::add);
        CompletableFuture<SendResult<String, ChatMessageAvro>> kafka = new CompletableFuture<>();
        when(chatProducer.sendChatMessage(any())).thenReturn(kafka);

        submit(action);
        assertThat(tasks).isEmpty();
        kafka.completeExceptionally(new IllegalStateException("Kafka down"));

        verifyNoInteractions(webSocketErrorHandler);
        verify(redisTemplate, never()).delete(anyCollection());
        assertThat(tasks).hasSize(1);
        tasks.remove().run();
        verify(webSocketErrorHandler).handleChatError(eq("alice"), same(request(action)), anyString());
        verify(redisTemplate).delete(List.of("chat:recent:hash:alice_bob", "chat:recent:zset:alice_bob"));
    }

    private Object request(ActionType action) {
        return action == ActionType.EDIT ? edit : action == ActionType.REVOKE ? revoke : react;
    }

    private void submit(ActionType action) {
        switch (action) {
            case EDIT -> service.editMessage("alice", edit);
            case REVOKE -> service.revokeMessage("alice", revoke);
            case REACT -> service.reactToMessage("alice", react);
            default -> throw new AssertionError(action);
        }
    }

    @Test
    void testReactToMessage_NotFriends() {
        ReactionRequest request = new ReactionRequest();
        request.setRecipient("recipient");

        when(friendService.isFriend("sender", "recipient")).thenReturn(false);

        assertThatExceptionOfType(AccessForbiddenException.class)
                .isThrownBy(() -> service.reactToMessage("sender", request))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(request));
    }

    @Test
    void testReactToMessage_Success() {
        ReactionRequest request = new ReactionRequest();
        request.setRecipient("recipient");
        request.setMessageId("msg123");
        request.setReactionType(com.web.backend.common.ReactionType.HEART);

        when(friendService.isFriend("sender", "recipient")).thenReturn(true);

        ChatMessage message = new ChatMessage();
        message.setId("msg123");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        when(messageRepository.findById("msg123")).thenReturn(Optional.of(message));

        service.reactToMessage("sender", request);

        // Verify Redis updated
        verify(redisTemplate, atLeastOnce()).opsForHash();

        // Verify Kafka event published
        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
    }

    @Test
    void testReactToMessage_OtherUserMessage_PublishesReactionForConsumer() {
        ReactionRequest request = new ReactionRequest();
        request.setRecipient("recipient");
        request.setMessageId("msg123");
        request.setReactionType(ReactionType.HEART);
        ChatMessage message = new ChatMessage();
        message.setId("msg123");
        message.setSender("recipient");
        message.setRecipient("sender");
        message.setConversationId("recipient_sender");
        when(messageRepository.findById("msg123")).thenReturn(Optional.of(message));

        service.reactToMessage("sender", request);

        ChatMessageAvro event = lastPublishedMessage();
        assertThat(event.getActionType()).isEqualTo(ActionType.REACT.name());
        assertThat(event.getActionBy()).isEqualTo("sender");
        assertThat(event.getReactions()).containsEntry("sender", "HEART");
        assertThat(event.getNotificationId()).isNull();
        verifyNoInteractions(webSocketErrorHandler);
    }

    @Test
    void testReactToMessage_OwnMessage_PublishesReactionForConsumer() {
        ReactionRequest request = new ReactionRequest();
        request.setRecipient("recipient");
        request.setMessageId("msg123");
        request.setReactionType(ReactionType.HEART);
        ChatMessage message = new ChatMessage();
        message.setId("msg123");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        when(messageRepository.findById("msg123")).thenReturn(Optional.of(message));

        service.reactToMessage("sender", request);

        ChatMessageAvro event = lastPublishedMessage();
        assertThat(event.getActionType()).isEqualTo(ActionType.REACT.name());
        assertThat(event.getActionBy()).isEqualTo("sender");
        assertThat(event.getReactions()).containsEntry("sender", "HEART");
        assertThat(event.getNotificationId()).isNull();
        verifyNoInteractions(webSocketErrorHandler);
    }

    @Test
    void testReactToMessage_Forbidden_DifferentConversation() {
        ReactionRequest request = new ReactionRequest();
        request.setRecipient("recipient");
        request.setMessageId("msg123");
        request.setReactionType(com.web.backend.common.ReactionType.HEART);

        when(friendService.isFriend("sender", "recipient")).thenReturn(true);

        ChatMessage message = new ChatMessage();
        message.setId("msg123");
        message.setSender("other1");
        message.setRecipient("other2");
        message.setConversationId("other1_other2");
        when(messageRepository.findById("msg123")).thenReturn(Optional.of(message));

        assertThatExceptionOfType(AccessForbiddenException.class)
                .isThrownBy(() -> service.reactToMessage("sender", request))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(request));
    }

    @Test
    void testReactToMessage_AlreadyDeleted() {
        ReactionRequest request = new ReactionRequest();
        request.setRecipient("recipient");
        request.setMessageId("msg123");
        request.setReactionType(com.web.backend.common.ReactionType.HEART);

        when(friendService.isFriend("sender", "recipient")).thenReturn(true);

        ChatMessage message = new ChatMessage();
        message.setId("msg123");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        message.setDeleted(true);
        when(messageRepository.findById("msg123")).thenReturn(Optional.of(message));

        assertThatExceptionOfType(InvalidDataException.class)
                .isThrownBy(() -> service.reactToMessage("sender", request))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(request));
    }

    @Test
    void testEditMessage_Success() {
        EditMessageRequest request = new EditMessageRequest();
        request.setMessageId("msg1");
        request.setNewContent("Edited text");
        request.setRecipient("recipient");

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        message.setMessageType(com.web.backend.common.MessageType.CHAT);

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        service.editMessage("sender", request);

        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
    }

    @Test
    void testEditMessage_NotFoundInDb_ThrowsResourceNotFoundException() {
        EditMessageRequest request = new EditMessageRequest();
        request.setMessageId("msg1");
        request.setNewContent("Edited text");
        request.setRecipient("recipient");

        when(messageRepository.findById("msg1")).thenReturn(Optional.empty());

        assertThatExceptionOfType(ResourceNotFoundException.class)
                .isThrownBy(() -> service.editMessage("sender", request))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(request));
    }

    @Test
    void testEditMessage_InRedis_PublishesUpdatedMessage() {
        EditMessageRequest request = new EditMessageRequest();
        request.setMessageId("msg1");
        request.setNewContent("Edited text");
        request.setRecipient("recipient");

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        message.setMessageType(com.web.backend.common.MessageType.CHAT);

        when(redisTemplate.opsForHash()).thenReturn(hashOperations);
        when(hashOperations.get("chat:recent:hash:recipient_sender", "msg1")).thenReturn(message);

        service.editMessage("sender", request);
        assertThat(lastPublishedMessage().getContent()).isEqualTo("Edited text");
        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
    }

    @Test
    void testEditMessage_Forbidden() {
        EditMessageRequest request = new EditMessageRequest();
        request.setMessageId("msg1");
        request.setRecipient("recipient");

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setSender("other_user");
        message.setRecipient("recipient");
        message.setConversationId("recipient_other_user");

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        assertThatExceptionOfType(AccessForbiddenException.class)
                .isThrownBy(() -> service.editMessage("sender", request))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(request));
    }

    @Test
    void testEditMessage_NonChatMessage_ThrowsInvalidDataException() {
        EditMessageRequest request = new EditMessageRequest();
        request.setMessageId("msg1");
        request.setRecipient("recipient");
        request.setNewContent("New text");

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        message.setMessageType(null);

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        assertThatExceptionOfType(InvalidDataException.class)
                .isThrownBy(() -> service.editMessage("sender", request))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(request));
    }

    @Test
    void testEditMessage_AlreadyDeleted_ThrowsInvalidDataException() {
        EditMessageRequest request = new EditMessageRequest();
        request.setMessageId("msg1");
        request.setRecipient("recipient");
        request.setNewContent("New text");

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        message.setDeleted(true);
        message.setMessageType(com.web.backend.common.MessageType.CHAT);

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        assertThatExceptionOfType(InvalidDataException.class)
                .isThrownBy(() -> service.editMessage("sender", request))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(request));
    }

    @Test
    void testRevokeMessage_Success() {
        RevokeMessageRequest request = new RevokeMessageRequest();
        request.setMessageId("msg1");
        request.setRecipient("recipient");

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        message.setContent("Secret");
        message.setFileUrl("url");
        message.setStatus(MessageStatus.SENT);
        message.setMessageType(com.web.backend.common.MessageType.CHAT);

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        service.revokeMessage("sender", request);

        verify(redisTemplate).delete("unread_counts:recipient");
        verify(hashOperations, never()).increment(anyString(), anyString(), anyLong());
        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
    }

    @Test
    void testRevokeMessage_AlreadyReadStatus_DoesNotDecrementUnreadCount() {
        RevokeMessageRequest request = new RevokeMessageRequest();
        request.setMessageId("msg1");
        request.setRecipient("recipient");

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setConversationId("recipient_sender");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setContent("Hello");
        message.setStatus(MessageStatus.READ);
        message.setMessageType(com.web.backend.common.MessageType.CHAT);

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        service.revokeMessage("sender", request);

        verify(hashOperations, never()).increment(anyString(), anyString(), anyLong());
        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
    }

    @Test
    void testRevokeMessage_AlreadyReadViaWatermark_DoesNotDecrementUnreadCount() {
        RevokeMessageRequest request = new RevokeMessageRequest();
        request.setMessageId("msg1");
        request.setRecipient("recipient");

        Instant msgTime = Instant.parse("2026-09-17T10:00:00Z");
        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setConversationId("recipient_sender");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setContent("Hello");
        message.setTimestamp(msgTime);
        message.setStatus(MessageStatus.SENT); // Still SENT in stale cache
        message.setMessageType(com.web.backend.common.MessageType.CHAT);

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        service.revokeMessage("sender", request);

        verify(hashOperations, never()).increment(anyString(), anyString(), anyLong());
        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
    }

    @Test
    void testRevokeMessage_NonChatMessage_ThrowsInvalidDataException() {
        RevokeMessageRequest request = new RevokeMessageRequest();
        request.setMessageId("msg1");
        request.setRecipient("recipient");

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        message.setMessageType(null);

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        assertThatExceptionOfType(InvalidDataException.class)
                .isThrownBy(() -> service.revokeMessage("sender", request))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(request));
    }

    @Test
    void testRevokeMessage_AlreadyDeleted_Idempotent() {
        RevokeMessageRequest request = new RevokeMessageRequest();
        request.setMessageId("msg1");
        request.setRecipient("recipient");

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        message.setDeleted(true);
        message.setMessageType(com.web.backend.common.MessageType.CHAT);

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        service.revokeMessage("sender", request);

        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
        assertThat(lastPublishedMessage().getIsDeleted()).isTrue();
    }

    @Test
    void testReactToMessage_RemoveReaction() {
        ReactionRequest request = new ReactionRequest();
        request.setRecipient("recipient");
        request.setMessageId("msg1");
        request.setReactionType(null); // Removes reaction

        ChatMessage message = new ChatMessage();
        message.setId("msg1");
        message.setSender("sender");
        message.setRecipient("recipient");
        message.setConversationId("recipient_sender");
        when(messageRepository.findById("msg1")).thenReturn(Optional.of(message));

        when(friendService.isFriend("sender", "recipient")).thenReturn(true);

        service.reactToMessage("sender", request);

        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
    }

    @Test
    void testRevokeMessage_Forbidden() {
        RevokeMessageRequest request = new RevokeMessageRequest();
        request.setMessageId("msg1");
        request.setRecipient("recipient");

        ChatMessage dbMsg = new ChatMessage();
        dbMsg.setSender("other_user");
        dbMsg.setMessageType(com.web.backend.common.MessageType.CHAT);

        when(messageRepository.findById("msg1")).thenReturn(Optional.of(dbMsg));

        assertThatExceptionOfType(AccessForbiddenException.class)
                .isThrownBy(() -> service.revokeMessage("sender", request))
                .satisfies(ex -> assertThat(ex.getRequestData()).isSameAs(request));
    }

    private ChatMessageAvro lastPublishedMessage() {
        ArgumentCaptor<ChatMessageAvro> event = ArgumentCaptor.forClass(ChatMessageAvro.class);
        verify(chatProducer).sendChatMessage(event.capture());
        return event.getValue();
    }
}
