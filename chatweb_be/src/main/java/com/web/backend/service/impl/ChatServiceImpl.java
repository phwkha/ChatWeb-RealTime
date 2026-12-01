package com.web.backend.service.impl;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;

import jakarta.annotation.Resource;

import org.bson.types.ObjectId;
import org.springframework.beans.BeanUtils;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Service;

import com.web.backend.common.ActionType;
import com.web.backend.common.ContentType;
import com.web.backend.common.MessageStatus;
import com.web.backend.common.MessageType;
import com.web.backend.common.SystemMessageType;
import com.web.backend.common.UserStatus;
import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.request.ChatMessageRequest;
import com.web.backend.controller.request.EditMessageRequest;
import com.web.backend.controller.request.MessageSystemRequest;
import com.web.backend.controller.request.ReactionRequest;
import com.web.backend.controller.request.RevokeMessageRequest;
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
import com.web.backend.model.mongodb.ReadReceipt;
import com.web.backend.model.mongodb.SystemMessage;
import com.web.backend.model.postgres.UserEntity;
import com.web.backend.repository.MessageRepository;
import com.web.backend.repository.ReadReceiptRepository;
import com.web.backend.repository.SystemMessageRepository;
import com.web.backend.repository.UserRepository;
import com.web.backend.service.ChatService;
import com.web.backend.service.FriendService;
import com.web.backend.service.MessageModerationService;
import com.web.backend.service.RateLimitingService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j(topic = "CHAT-SERVICE")
@Service
@RequiredArgsConstructor
public class ChatServiceImpl implements ChatService {

    private final MessageRepository messageRepository;
    private final ReadReceiptRepository readReceiptRepository;
    private final UserRepository userRepository;
    private final SystemMessageRepository systemMessageRepository;
    private final FriendService friendService;
    private final RedisTemplate<String, Object> redisTemplate;
    private final org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;
    private final MessageMapper messageMapper;
    private final ChatProducer chatProducer;
    private final WebSocketErrorHandler webSocketErrorHandler;
    private final RateLimitingService rateLimitingService;
    private final MessageModerationService moderationService;

    @Resource(name = "taskExecutor")
    private Executor taskExecutor;

    private static final String CHAT_RECENT_HASH_STRING = "chat:recent:hash:";
    private static final String CHAT_RECENT_ZSET_STRING = "chat:recent:zset:";

    private static final String EMPTY_STRING = "";
    private static final String DELIMITER_UNDERSCORE_STRING = "_";
    private static final String DELIMITER_COLON_STRING = ":";

    private static final String WS_DEDUP_PREFIX_STRING = "ws:dedup:";
    private static final int WS_DEDUP_TTL_SECONDS = 300;

    private static final String RATE_LIMIT_WS_SEND_KEY_STRING = "ws_chat_send";
    private static final int RATE_LIMIT_WS_SEND_LIMIT = 30;
    private static final int RATE_LIMIT_WS_SEND_PERIOD_SECONDS = 60;

    private static final String RATE_LIMIT_WS_TYPING_KEY_STRING = "ws_chat_typing";
    private static final int RATE_LIMIT_WS_TYPING_LIMIT = 60;
    private static final int RATE_LIMIT_WS_TYPING_PERIOD_SECONDS = 60;

    private static final String RATE_LIMIT_WS_WORLD_KEY_STRING = "ws_chat_world";
    private static final int RATE_LIMIT_WS_WORLD_LIMIT = 1;
    private static final long RATE_LIMIT_WS_WORLD_PERIOD_SECONDS = 15;
    private static final long DEFAULT_WORLD_CHAT_TTL_HOURS = 24;

    private static final String ERROR_RATE_LIMIT_STRING = "error.auth.too_many_attempts";

    private static final Set<MessageType> ALLOWED_PRIVATE_MESSAGE_TYPES = Set.of(MessageType.CHAT, MessageType.TYPING);

    private static final String ERROR_MSG_RECIPIENT_NOT_FOUND_STRING = "error.msg.recipient_not_found";
    private static final String ERROR_MSG_SEND_DELETED_STRING = "error.msg.send_deleted";
    private static final String ERROR_MSG_SEND_LOCKED_STRING = "error.msg.send_locked";
    private static final String ERROR_MSG_NOT_FRIENDS_STRING = "error.msg.not_friends";
    private static final String ERROR_MSG_SYSTEM_OVERLOAD_STRING = "error.msg.system_overload";
    private static final String ERROR_MSG_SELF_SEND_STRING = "error.msg.self_send";
    private static final String ERROR_MSG_EMPTY_CONTENT_STRING = "error.msg.empty_content";
    private static final String ERROR_MSG_INVALID_TYPE_STRING = "error.msg.invalid_type";

    private static final String RATE_PREFIX_STRING = "ws_message_action:";
    private static final String ERROR_MSG_EDIT_FORBIDDEN_STRING = "error.msg.edit_forbidden";
    private static final String ERROR_MSG_DELETE_FORBIDDEN_STRING = "error.msg.delete_forbidden";
    private static final String ERROR_MSG_EDIT_DELETED_STRING = "error.msg.edit_deleted";
    private static final String UNREAD_COUNTS_STRING = "unread_counts:";
    private static final String READ_RECEIPT_KEY_STRING = "read_receipt:";
    private static final String ERROR_MSG_NOT_FOUND_STRING = "error.msg.not_found";

    @Override
    public void sendSystemMessage(String currentUsername, MessageSystemRequest request) {
        SystemMessage systemMsg = new SystemMessage();
        systemMsg.setSender(currentUsername);
        systemMsg.setType(SystemMessageType.ANNOUNCEMENT);
        systemMsg.setTimestamp(Instant.now());
        systemMsg.setExpiresAt(request.getSurvivalTime() == null ? null
                : Instant.now().plus(request.getSurvivalTime(), ChronoUnit.SECONDS));
        systemMsg.setContent(request.getContent());

        try {
            systemMessageRepository.save(Objects.requireNonNull(systemMsg));
            chatProducer.sendSystemMessage(systemMsg);
        } catch (Exception e) {
            log.error("Failed to save system message to database for user '{}'", currentUsername, e);
            throw new SystemOverloadException(Translator.tolocale(ERROR_MSG_SYSTEM_OVERLOAD_STRING), request, e);
        }
    }

    @Override
    public void sendWorldChatMessage(UserEntity user, WorldChatRequest request) {
        if (user == null || request == null) {
            throw new InvalidDataException("User and request cannot be null");
        }
        checkWorldChatRateLimit(user.getUsername());
        String content = request.getContent().trim();
        String checkedContent = moderationService.moderateText(content, request).orElse(content);

        SystemMessage worldMsg = new SystemMessage();
        worldMsg.setSender(user.getUsername());
        worldMsg.setType(SystemMessageType.WORLD_CHAT);
        worldMsg.setTimestamp(Instant.now());
        worldMsg.setExpiresAt(Instant.now().plus(DEFAULT_WORLD_CHAT_TTL_HOURS, ChronoUnit.HOURS));
        worldMsg.setContent(checkedContent);

        try {
            systemMessageRepository.save(worldMsg);
            chatProducer.sendSystemMessage(worldMsg);
        } catch (Exception e) {
            log.error("Failed to save world chat message to database for user '{}'", user.getUsername(), e);
            throw new SystemOverloadException(Translator.tolocale(ERROR_MSG_SYSTEM_OVERLOAD_STRING), request, e);
        }
    }

    @Override
    public void sendPrivateMessage(String sender, ChatMessageRequest request) {
        validateMessageType(request);
        applyRateLimit(sender, request.getMessageType());

        if (isDuplicateMessage(sender, request.getLocalId())) {
            log.warn("Duplicate WebSocket message detected: sender='{}', localId='{}'", sender,
                    request.getLocalId());
            return;
        }

        validatePrivateMessageRequest(sender, request);
        Optional<String> checkedContent = request.getMessageType() == MessageType.CHAT
                ? moderationService.moderateText(request.getContent(), request)
                : Optional.empty();
        String convId = generateConversationId(sender, request.getRecipient());
        ChatMessage chatMsg = buildChatMessage(sender, request, convId);
        checkedContent.ifPresent(chatMsg::setContent);
        publishChatMessage(chatMsg, convId, sender, request);
    }

    @Override
    public void editMessage(String senderUsername, EditMessageRequest request) {
        checkMessageActionRateLimit(senderUsername, ActionType.EDIT);
        String convId = generateConversationId(senderUsername, request.getRecipient());
        ChatMessage msg = getEditableMessage(senderUsername, convId, request);

        Optional<String> checkedContent = moderationService.moderateText(request.getNewContent(), request);
        if (checkedContent.isPresent()) {
            // A remote check can finish after another session revoked the message.
            msg = getEditableMessage(senderUsername, convId, request);
        }

        msg = copyMessage(msg);
        msg.setContent(checkedContent.orElse(request.getNewContent()));
        msg.setEdited(true);
        msg.setStatus(resolveCurrentStatus(msg));

        putMessageIfCached(convId, msg);
        publishMessageUpdate(msg, ActionType.EDIT, senderUsername, request);
    }

    private ChatMessage getEditableMessage(String senderUsername, String convId, EditMessageRequest request) {
        ChatMessage msg = getMessageFromDbOrRedis(request.getMessageId(), convId, request);

        if (!msg.getSender().equals(senderUsername) || !convId.equals(msg.getConversationId())) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_MSG_EDIT_FORBIDDEN_STRING), request);
        }

        if (msg.getMessageType() != MessageType.CHAT) {
            throw new InvalidDataException(Translator.tolocale(ERROR_MSG_INVALID_TYPE_STRING), request);
        }

        if (msg.isDeleted()) {
            throw new InvalidDataException(Translator.tolocale(ERROR_MSG_EDIT_DELETED_STRING), request);
        }
        return msg;
    }

    @Override
    public void revokeMessage(String senderUsername, RevokeMessageRequest request) {
        checkMessageActionRateLimit(senderUsername, ActionType.REVOKE);
        String convId = generateConversationId(senderUsername, request.getRecipient());

        ChatMessage msg = getMessageFromDbOrRedis(request.getMessageId(), convId, request);

        if (!msg.getSender().equals(senderUsername) || !convId.equals(msg.getConversationId())) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_MSG_DELETE_FORBIDDEN_STRING), request);
        }

        if (msg.getMessageType() != MessageType.CHAT) {
            throw new InvalidDataException(Translator.tolocale(ERROR_MSG_INVALID_TYPE_STRING), request);
        }

        msg = copyMessage(msg);
        msg.setContent(EMPTY_STRING);
        msg.setFileUrl(null);
        msg.setFileName(null);
        msg.setFileSize(null);
        msg.setReactions(null);
        msg.setDeleted(true);
        msg.setReacted(false);
        msg.setStatus(resolveCurrentStatus(msg));

        if (msg.getRecipient() != null) {
            try {
                redisTemplate.delete(UNREAD_COUNTS_STRING + msg.getRecipient());
            } catch (Exception e) {
                log.warn("Failed to evict unread count cache for recipient '{}'", msg.getRecipient(), e);
            }
        }

        putMessageIfCached(convId, msg);

        publishMessageUpdate(msg, ActionType.REVOKE, senderUsername, request);
    }

    @Override
    public void reactToMessage(String senderUsername, ReactionRequest request) {
        checkMessageActionRateLimit(senderUsername, ActionType.REACT);
        if (!friendService.isFriend(Objects.requireNonNull(senderUsername),
                Objects.requireNonNull(request.getRecipient()))) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_MSG_NOT_FRIENDS_STRING), request);
        }

        String convId = generateConversationId(senderUsername, request.getRecipient());

        ChatMessage msg = getMessageFromDbOrRedis(request.getMessageId(), convId, request);

        if (!convId.equals(msg.getConversationId())) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_MSG_EDIT_FORBIDDEN_STRING), request);
        }

        if (msg.isDeleted()) {
            throw new InvalidDataException(Translator.tolocale(ERROR_MSG_EDIT_DELETED_STRING), request);
        }

        msg = copyMessage(msg);
        Map<String, String> reactions = msg.getReactions();
        if (reactions == null) {
            reactions = new HashMap<>();
            msg.setReactions(reactions);
        }

        boolean isNewReaction = (request.getReactionType() != null);
        if (isNewReaction) {
            reactions.put(senderUsername, request.getReactionType().toString());
            msg.setReacted(true);
        } else {
            reactions.remove(senderUsername);
            msg.setReacted(!reactions.isEmpty());
        }
        msg.setStatus(resolveCurrentStatus(msg));

        putMessageIfCached(convId, msg);

        publishMessageUpdate(msg, ActionType.REACT, senderUsername, request);
    }

    private void checkMessageActionRateLimit(String senderUsername, ActionType action) {
        int limit = action == ActionType.REACT ? 30 : 20;
        String key = RATE_PREFIX_STRING + action.name() + DELIMITER_COLON_STRING + senderUsername;
        if (!rateLimitingService.isAllowed(key, limit, 60)) {
            throw new TooManyRequestsException(ERROR_RATE_LIMIT_STRING, 60);
        }
    }

    private ChatMessage copyMessage(ChatMessage source) {
        ChatMessage copy = new ChatMessage();
        BeanUtils.copyProperties(source, copy);
        copy.setReactions(source.getReactions() == null ? null : new HashMap<>(source.getReactions()));
        return copy;
    }

    private void publishMessageUpdate(ChatMessage message, ActionType action, String actor, Object request) {
        String errorMessage = Translator.tolocale(ERROR_MSG_SYSTEM_OVERLOAD_STRING);
        CompletableFuture<SendResult<String, ChatMessageAvro>> publication;
        try {
            ChatMessageAvro payload = messageMapper.toAvro(message);
            payload.setActionType(action.name());
            payload.setActionBy(actor);
            if (request instanceof EditMessageRequest editRequest) {
                // Use the existing client correlation field on edit events.
                payload.setLocalId(editRequest.getRequestId());
            }
            payload.setIsEdited(message.isEdited());
            payload.setIsDeleted(message.isDeleted());
            payload.setIsReacted(message.isReacted());
            publication = chatProducer.sendChatMessage(payload);
        } catch (RuntimeException failure) {
            invalidateMutationCache(message.getConversationId());
            throw new SystemOverloadException(errorMessage, request, failure);
        }
        publication.whenCompleteAsync((result, failure) -> handleMessageUpdatePublishResult(message, actor,
                request, errorMessage, failure), taskExecutor);
    }

    private void handleMessageUpdatePublishResult(ChatMessage message, String actor,
            Object request, String errorMessage, Throwable failure) {
        if (failure != null) {
            invalidateMutationCache(message.getConversationId());
            webSocketErrorHandler.handleChatError(actor, request, errorMessage);
        }
    }

    private void invalidateMutationCache(String conversationId) {
        try {
            redisTemplate.delete(List.of(CHAT_RECENT_HASH_STRING + conversationId,
                    CHAT_RECENT_ZSET_STRING + conversationId));
        } catch (RuntimeException cleanupFailure) {
            log.warn("Failed to invalidate message cache for conversation '{}'", conversationId, cleanupFailure);
        }
    }

    private void validateMessageType(ChatMessageRequest request) {
        if (request == null || request.getMessageType() == null
                || !ALLOWED_PRIVATE_MESSAGE_TYPES.contains(request.getMessageType())) {
            throw new InvalidDataException(Translator.tolocale(ERROR_MSG_INVALID_TYPE_STRING), request);
        }
    }

    private void applyRateLimit(String sender, MessageType messageType) {
        if (messageType == MessageType.CHAT) {
            checkRateLimit(sender);
        } else if (messageType == MessageType.TYPING) {
            checkTypingRateLimit(sender);
        }
    }

    private boolean isDuplicateMessage(String sender, String localId) {
        if (localId == null || localId.trim().isEmpty()) {
            return false;
        }
        String dedupKey = WS_DEDUP_PREFIX_STRING + sender + DELIMITER_COLON_STRING + localId;
        Boolean isNew = stringRedisTemplate.opsForValue()
                .setIfAbsent(dedupKey, "1", java.time.Duration.ofSeconds(WS_DEDUP_TTL_SECONDS));
        return Boolean.FALSE.equals(isNew);
    }

    private void publishChatMessage(ChatMessage chatMsg, String convId, String sender,
            ChatMessageRequest request) {
        String errorMessage = Translator.tolocale(ERROR_MSG_SYSTEM_OVERLOAD_STRING);
        try {
            if (chatMsg.getMessageType() == MessageType.CHAT) {
                cacheMessageToRedis(chatMsg);
            }
            ChatMessageAvro payload = messageMapper.toAvro(chatMsg);
            payload.setLocalId(request.getLocalId());
            payload.setActionType(ActionType.CREATE.name());
            chatProducer.sendChatMessage(payload).whenCompleteAsync(
                    (result, ex) -> handleKafkaPublishResult(chatMsg, convId, sender, request, errorMessage, ex),
                    taskExecutor);
        } catch (Exception syncEx) {
            log.error("Synchronous error publishing message '{}' to Kafka", chatMsg.getId(), syncEx);
            if (chatMsg.getMessageType() == MessageType.CHAT) {
                rollbackRedisCache(convId, chatMsg);
            }
            throw new SystemOverloadException(errorMessage, request, syncEx);
        }
    }

    private void handleKafkaPublishResult(ChatMessage chatMsg, String convId, String sender,
            ChatMessageRequest request, String errorMessage, Throwable ex) {
        if (chatMsg.getMessageType() != MessageType.CHAT) {
            return;
        }
        if (ex != null) {
            rollbackRedisCache(convId, chatMsg);
            webSocketErrorHandler.handleChatError(sender, request, errorMessage);
        }
    }

    private void validatePrivateMessageRequest(String sender, ChatMessageRequest request) {
        if (sender.equals(request.getRecipient())) {
            throw new InvalidDataException(Translator.tolocale(ERROR_MSG_SELF_SEND_STRING), request);
        }

        if (request.getMessageType() == null
                || !ALLOWED_PRIVATE_MESSAGE_TYPES.contains(request.getMessageType())) {
            throw new InvalidDataException(Translator.tolocale(ERROR_MSG_INVALID_TYPE_STRING), request);
        }
        boolean hasContent = request.getContent() != null && !request.getContent().trim().isEmpty();
        boolean hasFile = request.getFileUrl() != null && !request.getFileUrl().trim().isEmpty();
        if (!hasContent && !hasFile) {
            throw new InvalidDataException(Translator.tolocale(ERROR_MSG_EMPTY_CONTENT_STRING), request);
        }

        UserStatus recipientStatus = userRepository.findUserStatusByUsername(request.getRecipient())
                .orElseThrow(
                        () -> new ResourceNotFoundException(Translator.tolocale(ERROR_MSG_RECIPIENT_NOT_FOUND_STRING),
                                request));

        if (recipientStatus == UserStatus.INACTIVE) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_MSG_SEND_DELETED_STRING), request);
        }
        if (recipientStatus == UserStatus.LOCKED) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_MSG_SEND_LOCKED_STRING), request);
        }
        if (!friendService.isFriend(Objects.requireNonNull(sender),
                Objects.requireNonNull(request.getRecipient()))) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_MSG_NOT_FRIENDS_STRING), request);
        }
    }

    private ChatMessage buildChatMessage(String sender, ChatMessageRequest request, String convId) {
        ChatMessage chatMsg = messageMapper.toEntity(request);
        chatMsg.setConversationId(convId);
        chatMsg.setSender(sender);
        chatMsg.setId(new ObjectId().toHexString());
        chatMsg.setStatus(MessageStatus.SENT);
        chatMsg.setEdited(false);
        chatMsg.setDeleted(false);
        chatMsg.setReacted(false);
        chatMsg.setReactions(null);
        if (chatMsg.getTimestamp() == null) {
            chatMsg.setTimestamp(Instant.now());
        }
        if (chatMsg.getContent() == null) {
            chatMsg.setContent(EMPTY_STRING);
        }
        if (chatMsg.getContentType() == null) {
            chatMsg.setContentType(ContentType.TEXT);
        }
        return chatMsg;
    }

    private void rollbackRedisCache(String convId, ChatMessage chatMsg) {
        if (chatMsg == null) {
            return;
        }
        try {
            String hashKey = CHAT_RECENT_HASH_STRING + convId;
            String zsetKey = CHAT_RECENT_ZSET_STRING + convId;
            redisTemplate.opsForZSet().remove(zsetKey, chatMsg.getId());
            redisTemplate.opsForHash().delete(hashKey, chatMsg.getId());
        } catch (Exception redisEx) {
            log.error("Failed to rollback Redis cache for message '{}' in conversation '{}'",
                    chatMsg.getId(), convId, redisEx);
        }
    }

    @SuppressWarnings("java:S9395")
    private void cacheMessageToRedis(ChatMessage chatMsg) {
        if (chatMsg == null || chatMsg.getMessageType() != MessageType.CHAT) {
            return;
        }
        String convId = chatMsg.getConversationId();
        if (convId == null) {
            return;
        }
        log.debug("Caching message '{}' from sender '{}' to Redis", chatMsg.getId(), chatMsg.getSender());
        try {
            String hashKey = CHAT_RECENT_HASH_STRING + convId;
            String zsetKey = CHAT_RECENT_ZSET_STRING + convId;
            double score = chatMsg.getTimestamp().toEpochMilli();
            Duration chatTtl = getRandomTtl(3600, 300);

            redisTemplate.executePipelined(new SessionCallback<Object>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> Object execute(RedisOperations<K, V> operations) {
                    RedisOperations<String, Object> ops = (RedisOperations<String, Object>) operations;
                    ops.opsForHash().put(hashKey, chatMsg.getId(), chatMsg);
                    ops.opsForZSet().add(zsetKey, chatMsg.getId(), score);
                    ops.expire(hashKey, chatTtl);
                    ops.expire(zsetKey, chatTtl);
                    return null;
                }
            });

            Set<Object> keysToRemove = redisTemplate.opsForZSet().range(zsetKey, 0, -51);
            if (keysToRemove != null && !keysToRemove.isEmpty()) {
                redisTemplate.opsForHash().delete(hashKey, keysToRemove.toArray());
                redisTemplate.opsForZSet().removeRange(zsetKey, 0, -51);
            }
        } catch (Exception e) {
            log.warn("Failed to cache message '{}' to Redis, continuing pipeline", chatMsg.getId(), e);
        }
    }

    private Duration getRandomTtl(long baseSeconds, long jitterSeconds) {
        long jitter = ThreadLocalRandom.current().nextLong(-jitterSeconds, jitterSeconds + 1);
        return Duration.ofSeconds(Math.max(10, baseSeconds + jitter));
    }

    private void checkRateLimit(String sender) {
        String targetKey = RATE_LIMIT_WS_SEND_KEY_STRING + DELIMITER_COLON_STRING + sender;
        boolean allowed = rateLimitingService.isAllowed(
                targetKey, RATE_LIMIT_WS_SEND_LIMIT, RATE_LIMIT_WS_SEND_PERIOD_SECONDS);
        if (!allowed) {
            throw new TooManyRequestsException(ERROR_RATE_LIMIT_STRING, RATE_LIMIT_WS_SEND_PERIOD_SECONDS);
        }
    }

    private void checkTypingRateLimit(String sender) {
        String targetKey = RATE_LIMIT_WS_TYPING_KEY_STRING + DELIMITER_COLON_STRING + sender;
        boolean allowed = rateLimitingService.isAllowed(
                targetKey, RATE_LIMIT_WS_TYPING_LIMIT, RATE_LIMIT_WS_TYPING_PERIOD_SECONDS);
        if (!allowed) {
            throw new TooManyRequestsException(ERROR_RATE_LIMIT_STRING, RATE_LIMIT_WS_TYPING_PERIOD_SECONDS);
        }
    }

    private void checkWorldChatRateLimit(String sender) {
        String targetKey = RATE_LIMIT_WS_WORLD_KEY_STRING + DELIMITER_COLON_STRING + sender;
        boolean allowed = rateLimitingService.isAllowed(
                targetKey, RATE_LIMIT_WS_WORLD_LIMIT, RATE_LIMIT_WS_WORLD_PERIOD_SECONDS);
        if (!allowed) {
            throw new TooManyRequestsException(ERROR_RATE_LIMIT_STRING, RATE_LIMIT_WS_WORLD_PERIOD_SECONDS);
        }
    }

    private String generateConversationId(String user1, String user2) {
        return (user1.compareTo(user2) < 0) ? user1 + DELIMITER_UNDERSCORE_STRING + user2
                : user2 + DELIMITER_UNDERSCORE_STRING + user1;
    }

    private void putMessageIfCached(String conversationId, ChatMessage updatedMsg) {
        if (updatedMsg == null || updatedMsg.getId() == null) {
            return;
        }
        try {
            String hashKey = CHAT_RECENT_HASH_STRING + conversationId;
            Boolean exists = redisTemplate.opsForHash().hasKey(hashKey, updatedMsg.getId());
            if (Boolean.TRUE.equals(exists)) {
                redisTemplate.opsForHash().put(hashKey, updatedMsg.getId(), updatedMsg);
                log.debug("Synchronized updated message '{}' to Redis cache for conv '{}'", updatedMsg.getId(),
                        conversationId);
            }
        } catch (Exception e) {
            log.warn("Failed to update message '{}' in Redis cache for conv '{}'", updatedMsg.getId(), conversationId,
                    e);
        }
    }

    private ChatMessage getMessageFromDbOrRedis(String messageId, String convId, Object request) {
        String hashKey = CHAT_RECENT_HASH_STRING + convId;
        try {
            Object redisObj = redisTemplate.opsForHash().get(hashKey, messageId);
            if (redisObj != null) {
                return (ChatMessage) redisObj;
            }
        } catch (Exception e) {
            log.warn("Failed to check Redis cache for message '{}' in conv '{}'", messageId, convId, e);
        }
        return messageRepository.findById(messageId)
                .orElseThrow(
                        () -> new ResourceNotFoundException(Translator.tolocale(ERROR_MSG_NOT_FOUND_STRING), request));
    }

    private Instant getLastReadTimestamp(String conversationId, String username) {
        if (conversationId == null || username == null) {
            return null;
        }
        String key = READ_RECEIPT_KEY_STRING + conversationId + DELIMITER_COLON_STRING + username;
        try {
            Object val = redisTemplate.opsForValue().get(key);
            if (val != null) {
                return Instant.parse(val.toString());
            }
        } catch (Exception e) {
            log.warn("Failed to get read receipt from Redis for key '{}'", key, e);
        }

        try {
            Optional<ReadReceipt> receiptOpt = readReceiptRepository.findByConversationIdAndUsername(conversationId,
                    username);
            if (receiptOpt.isPresent() && receiptOpt.get().getLastReadTimestamp() != null) {
                Instant ts = receiptOpt.get().getLastReadTimestamp();
                cacheReadTimestamp(key, ts);
                return ts;
            }
        } catch (Exception e) {
            log.warn("Failed to get read receipt from MongoDB for conv '{}' and user '{}'", conversationId, username,
                    e);
        }
        return null;
    }

    private void cacheReadTimestamp(String key, Instant timestamp) {
        try {
            redisTemplate.opsForValue().set(key, timestamp.toString(), Duration.ofDays(7));
        } catch (Exception e) {
            log.warn("Failed to populate read receipt in Redis for key '{}'", key, e);
        }
    }

    private MessageStatus resolveCurrentStatus(ChatMessage message) {
        if (message == null) {
            return MessageStatus.SENT;
        }
        String convId = message.getConversationId();
        String recipient = message.getRecipient();
        if (convId != null && recipient != null) {
            Instant recipientReadTime = getLastReadTimestamp(convId, recipient);
            if (recipientReadTime != null && message.getTimestamp() != null
                    && !message.getTimestamp().isAfter(recipientReadTime)) {
                return MessageStatus.READ;
            }
        }
        return MessageStatus.SENT;
    }

}
