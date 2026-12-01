package com.web.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import com.web.backend.common.MessageType;
import com.web.backend.common.SystemMessageType;
import com.web.backend.common.UserStatus;
import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.request.ChatMessageRequest;
import com.web.backend.controller.request.MessageSystemRequest;
import com.web.backend.controller.request.WorldChatRequest;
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
import com.web.backend.model.mongodb.SystemMessage;
import com.web.backend.model.postgres.RoleEntity;
import com.web.backend.model.postgres.UserEntity;
import com.web.backend.repository.SystemMessageRepository;
import com.web.backend.repository.UserRepository;
import com.web.backend.service.impl.ChatServiceImpl;

@ExtendWith(MockitoExtension.class)
class ChatServiceTest {

    @Mock
    private UserRepository userRepository;
    @Mock
    private SystemMessageRepository systemMessageRepository;
    @Mock
    private FriendService friendService;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private MessageMapper messageMapper;
    @Mock
    private ChatProducer chatProducer;
    @Mock
    private WebSocketErrorHandler webSocketErrorHandler;
    @Mock
    private RateLimitingService rateLimitingService;
    @Mock
    private MessageModerationService moderationService;

    @Mock
    private ListOperations<String, Object> listOperations;
    @Mock
    private HashOperations<String, Object, Object> hashOperations;
    @Mock
    private ZSetOperations<String, Object> zSetOperations;
    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private ChatServiceImpl chatService;

    private UserEntity recipientUser;

    @BeforeEach
    void setUp() {
        // StringRedisTemplate also extends RedisTemplate, so bind the two mocks explicitly.
        ReflectionTestUtils.setField(chatService, "redisTemplate", redisTemplate);
        ReflectionTestUtils.setField(chatService, "stringRedisTemplate", stringRedisTemplate);
        ReflectionTestUtils.setField(chatService, "taskExecutor", (Executor) Runnable::run);
        ResourceBundleMessageSource messageSource = mock(ResourceBundleMessageSource.class);
        lenient().when(messageSource.getMessage(anyString(), any(), any())).thenReturn("Mocked Error Message");
        Translator.setStaticMessageSource(messageSource);

        recipientUser = new UserEntity();
        recipientUser.setUsername("recipient");
        recipientUser.setUserStatus(UserStatus.ACTIVE);

        lenient().when(redisTemplate.opsForHash()).thenReturn(hashOperations);
        lenient().when(redisTemplate.opsForZSet()).thenReturn(zSetOperations);
        lenient().when(redisTemplate.opsForList()).thenReturn(listOperations);
        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(messageMapper.toAvro(any())).thenAnswer(inv -> {
            ChatMessage entity = inv.getArgument(0);
            ChatMessageAvro payload = new ChatMessageAvro();
            if (entity != null) {
                payload.setId(entity.getId());
                payload.setContent(entity.getContent());
                payload.setSender(entity.getSender());
                payload.setRecipient(entity.getRecipient());
                payload.setMessageType(entity.getMessageType() != null ? entity.getMessageType().name() : null);
                payload.setContentType(entity.getContentType() != null ? entity.getContentType().name() : null);
                payload.setTimestamp(entity.getTimestamp() != null ? entity.getTimestamp().toString() : null);
            }
            return payload;
        });
        lenient().when(rateLimitingService.isAllowed(anyString(), anyInt(), anyLong())).thenReturn(true);
    }

    @Test
    void testSendPrivateMessage_RecipientNotFound() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.empty());

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Hello!");
        request.setMessageType(MessageType.CHAT);

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testSendPrivateMessage_SelfSend_ThrowsInvalidDataException() {
        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("sender");
        request.setContent("Hello myself!");

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(InvalidDataException.class);
    }

    @Test
    void testSendPrivateMessage_EmptyContentAndFile_ThrowsInvalidDataException() {
        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("   ");
        request.setFileUrl(null);
        request.setMessageType(MessageType.CHAT);

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(InvalidDataException.class);
    }

    @Test
    void testSendPrivateMessage_RecipientInactive() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.INACTIVE));

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Hello!");
        request.setMessageType(MessageType.CHAT);

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testSendPrivateMessage_RecipientLocked() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.LOCKED));

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Hello!");
        request.setMessageType(MessageType.CHAT);

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testSendPrivateMessage_NotFriends() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.ACTIVE));
        when(friendService.isFriend("sender", "recipient")).thenReturn(false);

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Hello!");
        request.setMessageType(MessageType.CHAT);

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testSendPrivateMessage_Success() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.ACTIVE));
        when(friendService.isFriend("sender", "recipient")).thenReturn(true);

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Hello!");
        request.setMessageType(MessageType.CHAT);

        ChatMessage chatMessage = new ChatMessage();
        chatMessage.setMessageType(MessageType.CHAT);
        when(messageMapper.toEntity(request)).thenReturn(chatMessage);

        @SuppressWarnings("unchecked")
        SendResult<String, ChatMessageAvro> sendResult = mock(SendResult.class, RETURNS_DEEP_STUBS);
        CompletableFuture<SendResult<String, ChatMessageAvro>> future = CompletableFuture.completedFuture(sendResult);
        when(chatProducer.sendChatMessage(any())).thenReturn(future);

        chatService.sendPrivateMessage("sender", request);

        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
        assertThat(chatMessage.isEdited()).isFalse();
        assertThat(chatMessage.isDeleted()).isFalse();
        assertThat(chatMessage.isReacted()).isFalse();
        assertThat(chatMessage.getReactions()).isNull();
    }

    @Test
    void publishesOnlyModeratedTextForPrivateMessages() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.ACTIVE));
        when(friendService.isFriend("sender", "recipient")).thenReturn(true);
        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Original text");
        request.setMessageType(MessageType.CHAT);
        when(moderationService.moderateText("Original text", request)).thenReturn(Optional.of("Masked text"));
        ChatMessage mapped = new ChatMessage();
        mapped.setMessageType(MessageType.CHAT);
        mapped.setContent(request.getContent());
        when(messageMapper.toEntity(request)).thenReturn(mapped);
        when(chatProducer.sendChatMessage(any())).thenReturn(CompletableFuture.completedFuture(null));

        chatService.sendPrivateMessage("sender", request);

        ArgumentCaptor<ChatMessageAvro> event = ArgumentCaptor.forClass(ChatMessageAvro.class);
        verify(chatProducer).sendChatMessage(event.capture());
        assertThat(event.getValue().getContent()).isEqualTo("Masked text");
        assertThat(request.getContent()).isEqualTo("Original text");
    }

    @Test
    void blockedPrivateMessagesNeverReachTheCacheOrKafka() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.ACTIVE));
        when(friendService.isFriend("sender", "recipient")).thenReturn(true);
        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Original text");
        request.setMessageType(MessageType.CHAT);
        when(moderationService.moderateText("Original text", request))
                .thenThrow(new InvalidDataException("Blocked", request));

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(InvalidDataException.class);
        verifyNoInteractions(redisTemplate, chatProducer, messageMapper);
    }

    @Test
    void testSendPrivateMessage_WithLocalId_NewMessage_ProcessedSuccessfully() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.ACTIVE));
        when(friendService.isFriend("sender", "recipient")).thenReturn(true);
        when(valueOperations.setIfAbsent(eq("ws:dedup:sender:loc-new-123"), eq("1"), any(Duration.class)))
                .thenReturn(Boolean.TRUE);

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("New deduplicated message");
        request.setMessageType(MessageType.CHAT);
        request.setLocalId("loc-new-123");

        ChatMessage chatMessage = new ChatMessage();
        chatMessage.setMessageType(MessageType.CHAT);
        when(messageMapper.toEntity(request)).thenReturn(chatMessage);

        @SuppressWarnings("unchecked")
        SendResult<String, ChatMessageAvro> sendResult = mock(SendResult.class, RETURNS_DEEP_STUBS);
        CompletableFuture<SendResult<String, ChatMessageAvro>> future = CompletableFuture.completedFuture(sendResult);
        when(chatProducer.sendChatMessage(any())).thenReturn(future);

        chatService.sendPrivateMessage("sender", request);

        verify(valueOperations).setIfAbsent(eq("ws:dedup:sender:loc-new-123"), eq("1"), any(Duration.class));
        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
        assertThat(chatMessage.isEdited()).isFalse();
        assertThat(chatMessage.isDeleted()).isFalse();
    }

    @Test
    void testSendPrivateMessage_WithLocalId_DuplicateMessage_Suppressed() {
        when(valueOperations.setIfAbsent(eq("ws:dedup:sender:loc-dup-456"), eq("1"), any(Duration.class)))
                .thenReturn(Boolean.FALSE);

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Duplicate message");
        request.setMessageType(MessageType.CHAT);
        request.setLocalId("loc-dup-456");

        chatService.sendPrivateMessage("sender", request);

        verify(valueOperations).setIfAbsent(eq("ws:dedup:sender:loc-dup-456"), eq("1"), any(Duration.class));
        verify(userRepository, never()).findUserStatusByUsername(anyString());
        verify(friendService, never()).isFriend(anyString(), anyString());
        verify(chatProducer, never()).sendChatMessage(any());
    }

    @Test
    void testSendSystemMessage_Success() {
        MessageSystemRequest request = new MessageSystemRequest();
        request.setContent("System rebooting in 5 mins");
        request.setSurvivalTime(300L);

        when(systemMessageRepository.save(any(SystemMessage.class))).thenReturn(new SystemMessage());

        @SuppressWarnings("unchecked")
        SendResult<String, Object> sendResult = mock(SendResult.class, RETURNS_DEEP_STUBS);
        CompletableFuture<SendResult<String, Object>> future = CompletableFuture.completedFuture(sendResult);
        when(chatProducer.sendSystemMessage(any())).thenReturn(future);

        chatService.sendSystemMessage("admin", request);

        verify(systemMessageRepository).save(any(SystemMessage.class));
        verify(chatProducer).sendSystemMessage(any(SystemMessage.class));
    }

    @Test
    void testSendPrivateMessage_KafkaException() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.ACTIVE));
        when(friendService.isFriend("sender", "recipient")).thenReturn(true);

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Hello!");
        request.setMessageType(MessageType.CHAT);

        ChatMessage chatMessage = new ChatMessage();
        chatMessage.setId("msg123");
        chatMessage.setMessageType(MessageType.CHAT);
        chatMessage.setTimestamp(Instant.now());
        when(messageMapper.toEntity(request)).thenReturn(chatMessage);

        CompletableFuture<SendResult<String, ChatMessageAvro>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Kafka down"));
        when(chatProducer.sendChatMessage(any())).thenReturn(failedFuture);

        chatService.sendPrivateMessage("sender", request);

        verify(webSocketErrorHandler).handleChatError(eq("sender"), eq(request), anyString());
    }

    @Test
    void kafkaFailureCleanupRunsOnTheConfiguredExecutorWithTheCapturedErrorMessage() {
        ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        ReflectionTestUtils.setField(chatService, "taskExecutor", (Executor) tasks::add);
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.ACTIVE));
        when(friendService.isFriend("sender", "recipient")).thenReturn(true);
        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Hello!");
        request.setMessageType(MessageType.CHAT);
        ChatMessage message = new ChatMessage();
        message.setMessageType(MessageType.CHAT);
        when(messageMapper.toEntity(request)).thenReturn(message);
        CompletableFuture<SendResult<String, ChatMessageAvro>> kafka = new CompletableFuture<>();
        when(chatProducer.sendChatMessage(any())).thenReturn(kafka);

        chatService.sendPrivateMessage("sender", request);
        assertThat(tasks).isEmpty();
        kafka.completeExceptionally(new IllegalStateException("Kafka down"));

        verify(webSocketErrorHandler, never()).handleChatError(anyString(), any(), anyString());
        verify(hashOperations, never()).delete(anyString(), any());
        verify(zSetOperations, never()).remove(anyString(), any());
        assertThat(tasks).hasSize(1);
        ResourceBundleMessageSource otherMessages = mock(ResourceBundleMessageSource.class);
        Translator.setStaticMessageSource(otherMessages);
        tasks.remove().run();

        verify(hashOperations).delete("chat:recent:hash:recipient_sender", message.getId());
        verify(zSetOperations).remove("chat:recent:zset:recipient_sender", message.getId());
        verify(webSocketErrorHandler).handleChatError("sender", request, "Mocked Error Message");
    }

    @Test
    void testSendSystemMessage_KafkaException() {
        MessageSystemRequest request = new MessageSystemRequest();
        request.setContent("System rebooting in 5 mins");

        when(systemMessageRepository.save(any(SystemMessage.class))).thenReturn(new SystemMessage());

        CompletableFuture<SendResult<String, Object>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Kafka down"));
        when(chatProducer.sendSystemMessage(any())).thenReturn(failedFuture);

        chatService.sendSystemMessage("admin", request);

        verify(systemMessageRepository).save(any(SystemMessage.class));
        verify(webSocketErrorHandler, never()).handleChatError(any(), any(), any());
    }

    @Test
    void testSendSystemMessage_DbException_ThrowsSystemOverloadException() {
        MessageSystemRequest request = new MessageSystemRequest();
        request.setContent("System rebooting in 5 mins");

        when(systemMessageRepository.save(any(SystemMessage.class))).thenThrow(new RuntimeException("MongoDB down"));

        assertThatThrownBy(() -> chatService.sendSystemMessage("admin", request))
                .isInstanceOf(SystemOverloadException.class);
        verify(webSocketErrorHandler, never()).handleChatError(any(), any(), any());
        verify(chatProducer, never()).sendSystemMessage(any());
    }

    @Test
    void testBuildChatMessage_NullFields() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.ACTIVE));
        when(friendService.isFriend("sender", "recipient")).thenReturn(true);

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("File Msg");
        request.setFileUrl("http://file.com");
        request.setMessageType(MessageType.CHAT);

        ChatMessage chatMessage = new ChatMessage();
        chatMessage.setContent(null);
        chatMessage.setContentType(null);
        chatMessage.setTimestamp(null);
        chatMessage.setMessageType(MessageType.CHAT);
        when(messageMapper.toEntity(request)).thenReturn(chatMessage);

        @SuppressWarnings("unchecked")
        SendResult<String, ChatMessageAvro> sendResult = mock(SendResult.class, RETURNS_DEEP_STUBS);
        CompletableFuture<SendResult<String, ChatMessageAvro>> future = CompletableFuture.completedFuture(sendResult);
        when(chatProducer.sendChatMessage(any())).thenReturn(future);

        chatService.sendPrivateMessage("sender", request);

        assertThat(chatMessage.getContent()).isEmpty();
        assertThat(chatMessage.getContentType()).isEqualTo(com.web.backend.common.ContentType.TEXT);
        assertThat(chatMessage.getTimestamp()).isNotNull();
    }

    @Test
    void testSendPrivateMessage_RateLimitExceeded_ThrowsTooManyRequestsException() {
        when(rateLimitingService.isAllowed(anyString(), anyInt(), anyLong())).thenReturn(false);

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Hello!");
        request.setMessageType(MessageType.CHAT);

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(TooManyRequestsException.class);
    }

    @Test
    void testSendPrivateMessage_InvalidMessageType_ThrowsInvalidDataException() {
        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("Hello!");
        request.setMessageType(null);
        request.setLocalId("loc-123");

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(InvalidDataException.class);

        verify(rateLimitingService, never()).isAllowed(anyString(), anyInt(), anyLong());
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void testSendPrivateMessage_TypingMessage_Allowed() {
        when(userRepository.findUserStatusByUsername("recipient")).thenReturn(Optional.of(UserStatus.ACTIVE));
        when(friendService.isFriend("sender", "recipient")).thenReturn(true);
        when(rateLimitingService.isAllowed(eq("ws_chat_typing:sender"), eq(60), eq(60L))).thenReturn(true);

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("typing...");
        request.setMessageType(MessageType.TYPING);

        ChatMessage chatMessage = new ChatMessage();
        chatMessage.setMessageType(MessageType.TYPING);
        when(messageMapper.toEntity(request)).thenReturn(chatMessage);

        @SuppressWarnings("unchecked")
        SendResult<String, ChatMessageAvro> sendResult = mock(SendResult.class, RETURNS_DEEP_STUBS);
        CompletableFuture<SendResult<String, ChatMessageAvro>> future = CompletableFuture.completedFuture(sendResult);
        when(chatProducer.sendChatMessage(any())).thenReturn(future);

        chatService.sendPrivateMessage("sender", request);

        verify(rateLimitingService).isAllowed(eq("ws_chat_typing:sender"), eq(60), eq(60L));
        verify(rateLimitingService, never()).isAllowed(eq("ws_chat_send:sender"), anyInt(), anyLong());
        verify(chatProducer).sendChatMessage(any(ChatMessageAvro.class));
    }

    @Test
    void testSendPrivateMessage_TypingRateLimitExceeded_ThrowsTooManyRequestsException() {
        when(rateLimitingService.isAllowed(eq("ws_chat_typing:sender"), eq(60), eq(60L))).thenReturn(false);

        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("recipient");
        request.setContent("typing...");
        request.setMessageType(MessageType.TYPING);

        assertThatThrownBy(() -> chatService.sendPrivateMessage("sender", request))
                .isInstanceOf(TooManyRequestsException.class);

        verify(userRepository, never()).findUserStatusByUsername(anyString());
        verify(chatProducer, never()).sendChatMessage(any());
    }

    @Test
    void testSendWorldChatMessage_Success() {
        RoleEntity vipRole = new RoleEntity();
        vipRole.setName("VIP");

        UserEntity user = new UserEntity();
        user.setUsername("vip_user");
        user.setFirstName("John");
        user.setLastName("Doe");
        user.setAvatar("https://example.com/avatar.jpg");
        user.setRole(vipRole);

        WorldChatRequest request = new WorldChatRequest("Hello VIP World!");

        when(rateLimitingService.isAllowed(eq("ws_chat_world:vip_user"), eq(1), eq(15L))).thenReturn(true);
        @SuppressWarnings("unchecked")
        SendResult<String, Object> sendResult = mock(SendResult.class, RETURNS_DEEP_STUBS);
        when(chatProducer.sendSystemMessage(any())).thenReturn(CompletableFuture.completedFuture(sendResult));

        chatService.sendWorldChatMessage(user, request);

        ArgumentCaptor<SystemMessage> captor = ArgumentCaptor.forClass(SystemMessage.class);
        verify(systemMessageRepository).save(captor.capture());
        SystemMessage saved = captor.getValue();

        assertThat(saved.getSender()).isEqualTo("vip_user");
        assertThat(saved.getType()).isEqualTo(SystemMessageType.WORLD_CHAT);
        assertThat(saved.getContent()).isEqualTo("Hello VIP World!");
        assertThat(saved.getExpiresAt()).isNotNull();

        verify(chatProducer).sendSystemMessage(saved);
    }

    @Test
    void blockedWorldChatDoesNotSaveOrPublishTheMessage() {
        UserEntity user = new UserEntity();
        user.setUsername("sender");
        WorldChatRequest request = new WorldChatRequest("  Original text  ");
        when(moderationService.moderateText("Original text", request))
                .thenThrow(new InvalidDataException("Blocked", request));

        assertThatThrownBy(() -> chatService.sendWorldChatMessage(user, request))
                .isInstanceOf(InvalidDataException.class);
        verifyNoInteractions(systemMessageRepository, chatProducer);
    }

    @Test
    void testSendWorldChatMessage_RateLimitExceeded_ThrowsTooManyRequestsException() {
        UserEntity user = new UserEntity();
        user.setUsername("spammer_vip");

        WorldChatRequest request = new WorldChatRequest("Spamming!");

        when(rateLimitingService.isAllowed(eq("ws_chat_world:spammer_vip"), eq(1), eq(15L))).thenReturn(false);

        assertThatThrownBy(() -> chatService.sendWorldChatMessage(user, request))
                .isInstanceOf(TooManyRequestsException.class);

        verify(systemMessageRepository, never()).save(any());
        verify(chatProducer, never()).sendSystemMessage(any());
    }

    @Test
    void testSendWorldChatMessage_DbException_ThrowsSystemOverloadException() {
        UserEntity user = new UserEntity();
        user.setUsername("vip_user");

        WorldChatRequest request = new WorldChatRequest("Hello World!");

        when(rateLimitingService.isAllowed(eq("ws_chat_world:vip_user"), eq(1), eq(15L))).thenReturn(true);
        when(systemMessageRepository.save(any(SystemMessage.class))).thenThrow(new RuntimeException("MongoDB failure"));

        assertThatThrownBy(() -> chatService.sendWorldChatMessage(user, request))
                .isInstanceOf(SystemOverloadException.class);

        verify(chatProducer, never()).sendSystemMessage(any());
    }

    @Test
    void testSendWorldChatMessage_NullUserOrRequest_ThrowsInvalidDataException() {
        assertThatThrownBy(() -> chatService.sendWorldChatMessage(null, new WorldChatRequest("test")))
                .isInstanceOf(InvalidDataException.class);

        assertThatThrownBy(() -> chatService.sendWorldChatMessage(new UserEntity(), null))
                .isInstanceOf(InvalidDataException.class);
    }

    @Test
    void testSendWorldChatMessage_TrimsContent() {
        UserEntity user = new UserEntity();
        user.setUsername("vip_user");

        WorldChatRequest request = new WorldChatRequest("   Content with spaces   ");

        when(rateLimitingService.isAllowed(eq("ws_chat_world:vip_user"), eq(1), eq(15L))).thenReturn(true);
        @SuppressWarnings("unchecked")
        SendResult<String, Object> sendResult = mock(SendResult.class, RETURNS_DEEP_STUBS);
        when(chatProducer.sendSystemMessage(any())).thenReturn(CompletableFuture.completedFuture(sendResult));

        chatService.sendWorldChatMessage(user, request);

        ArgumentCaptor<SystemMessage> captor = ArgumentCaptor.forClass(SystemMessage.class);
        verify(systemMessageRepository).save(captor.capture());
        assertThat(captor.getValue().getContent()).isEqualTo("Content with spaces");
    }

    @Test
    void testSendSystemMessage_SetsAnnouncementType() {
        MessageSystemRequest request = new MessageSystemRequest();
        request.setContent("System reboot announcement");
        request.setSurvivalTime(3600L);

        @SuppressWarnings("unchecked")
        SendResult<String, Object> sendResult = mock(SendResult.class, RETURNS_DEEP_STUBS);
        when(chatProducer.sendSystemMessage(any())).thenReturn(CompletableFuture.completedFuture(sendResult));

        chatService.sendSystemMessage("admin", request);

        ArgumentCaptor<SystemMessage> captor = ArgumentCaptor.forClass(SystemMessage.class);
        verify(systemMessageRepository).save(captor.capture());
        SystemMessage saved = captor.getValue();

        assertThat(saved.getSender()).isEqualTo("admin");
        assertThat(saved.getType()).isEqualTo(SystemMessageType.ANNOUNCEMENT);
        assertThat(saved.getContent()).isEqualTo("System reboot announcement");
        assertThat(saved.getExpiresAt()).isNotNull();
    }
}
