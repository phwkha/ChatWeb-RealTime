package com.web.backend.kafka.consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import com.web.backend.common.ActionType;
import com.web.backend.common.MessageType;
import com.web.backend.kafka.avro.ChatMessageAvro;
import com.web.backend.mapper.MessageMapper;
import com.web.backend.model.mongodb.ChatMessage;

@ExtendWith(MockitoExtension.class)
class DatabaseWriteBehindConsumerTest {

    @Mock
    private MongoTemplate mongoTemplate;

    @Mock
    private MessageMapper messageMapper;

    @InjectMocks
    private DatabaseWriteBehindConsumer consumer;

    private BulkOperations bulkOps;

    @BeforeEach
    void setUp() {
        bulkOps = mock(BulkOperations.class);

    }

    @Test
    void testHandleDbPersistence_MixedActions() {
        ChatMessageAvro createMsg = new ChatMessageAvro();
        createMsg.setId("msg-create");
        createMsg.setMessageType(MessageType.CHAT.name());
        createMsg.setActionType(ActionType.CREATE.name());

        ChatMessageAvro editMsg = new ChatMessageAvro();
        editMsg.setId("msg-edit");
        editMsg.setMessageType(MessageType.CHAT.name());
        editMsg.setContent("Updated text");
        editMsg.setActionType(ActionType.EDIT.name());

        ChatMessageAvro revokeMsg = new ChatMessageAvro();
        revokeMsg.setId("msg-revoke");
        revokeMsg.setMessageType(MessageType.CHAT.name());
        revokeMsg.setActionType(ActionType.REVOKE.name());

        ChatMessageAvro reactMsg = new ChatMessageAvro();
        reactMsg.setId("msg-react");
        reactMsg.setMessageType(MessageType.CHAT.name());
        reactMsg.setActionType(ActionType.REACT.name());

        when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, ChatMessage.class)).thenReturn(bulkOps);
        when(messageMapper.toEntity(any(ChatMessageAvro.class))).thenAnswer(inv -> {
            ChatMessageAvro avro = inv.getArgument(0);
            ChatMessage entity = new ChatMessage();
            entity.setId(avro.getId());
            entity.setContent(avro.getContent());
            return entity;
        });

        consumer.handleDbPersistence(List.of(createMsg, editMsg, revokeMsg, reactMsg));

        verify(bulkOps, times(1)).insert(any(ChatMessage.class));
        verify(bulkOps, times(3)).upsert(any(Query.class), any(Update.class));
        verify(bulkOps).execute();
    }

    @Test
    void testHandleDltPersistence_CreateAction() {
        ChatMessageAvro createMsg = new ChatMessageAvro();
        createMsg.setId("msg-dlt-create");
        createMsg.setMessageType(MessageType.CHAT.name());
        createMsg.setActionType(ActionType.CREATE.name());

        ChatMessage entity = new ChatMessage();
        entity.setId("msg-dlt-create");
        when(messageMapper.toEntity(createMsg)).thenReturn(entity);

        consumer.handleDltPersistence(createMsg);

        verify(mongoTemplate).insert(entity);
    }

    @Test
    void testHandleDltPersistence_EditAction() {
        ChatMessageAvro editMsg = new ChatMessageAvro();
        editMsg.setId("msg-dlt-edit");
        editMsg.setMessageType(MessageType.CHAT.name());
        editMsg.setContent("Updated");
        editMsg.setActionType(ActionType.EDIT.name());

        ChatMessage entity = new ChatMessage();
        entity.setId("msg-dlt-edit");
        entity.setContent("Updated");
        when(messageMapper.toEntity(editMsg)).thenReturn(entity);

        consumer.handleDltPersistence(editMsg);

        verify(mongoTemplate).upsert(any(Query.class), any(Update.class), eq(ChatMessage.class));
    }

    @Test
    void testHandleDltPersistence_RevokeAction() {
        ChatMessageAvro revokeMsg = new ChatMessageAvro();
        revokeMsg.setId("msg-dlt-revoke");
        revokeMsg.setMessageType(MessageType.CHAT.name());
        revokeMsg.setActionType(ActionType.REVOKE.name());

        ChatMessage entity = new ChatMessage();
        entity.setId("msg-dlt-revoke");
        when(messageMapper.toEntity(revokeMsg)).thenReturn(entity);

        consumer.handleDltPersistence(revokeMsg);

        verify(mongoTemplate).upsert(any(Query.class), any(Update.class), eq(ChatMessage.class));
    }

    @Test
    void testHandleDltPersistence_ReactAction() {
        ChatMessageAvro reactMsg = new ChatMessageAvro();
        reactMsg.setId("msg-dlt-react");
        reactMsg.setMessageType(MessageType.CHAT.name());
        reactMsg.setActionType(ActionType.REACT.name());

        ChatMessage entity = new ChatMessage();
        entity.setId("msg-dlt-react");
        when(messageMapper.toEntity(reactMsg)).thenReturn(entity);

        consumer.handleDltPersistence(reactMsg);

        verify(mongoTemplate).upsert(any(Query.class), any(Update.class), eq(ChatMessage.class));
    }

    @ParameterizedTest
    @ValueSource(strings = { "alice", "bob" })
    void persistsReactionsInTheMessageDocument(String actor) {
        ChatMessageAvro event = reactionEvent(actor);
        prepareReaction(event);

        consumer.handleDbPersistence(List.of(event));

        var update = org.mockito.ArgumentCaptor.forClass(Update.class);
        verify(bulkOps).upsert(any(Query.class), update.capture());
        var fields = (org.bson.Document) update.getValue().getUpdateObject().get("$set");
        org.assertj.core.api.Assertions.assertThat(fields.get("reactions")).isEqualTo(java.util.Map.of(actor, "HEART"));
        org.assertj.core.api.Assertions.assertThat(fields.get("isReacted")).isEqualTo(true);
        verify(bulkOps).execute();
    }

    @Test
    void removingAReactionPersistsTheOtherRemainingReactions() {
        ChatMessageAvro event = reactionEvent("alice");
        event.setReactions(java.util.Map.of("bob", "LIKE"));
        event.setIsReacted(true);
        prepareReaction(event);

        consumer.handleDbPersistence(List.of(event));

        var update = org.mockito.ArgumentCaptor.forClass(Update.class);
        verify(bulkOps).upsert(any(Query.class), update.capture());
        var fields = (org.bson.Document) update.getValue().getUpdateObject().get("$set");
        org.assertj.core.api.Assertions.assertThat(fields.get("reactions")).isEqualTo(java.util.Map.of("bob", "LIKE"));
        org.assertj.core.api.Assertions.assertThat(fields.get("isReacted")).isEqualTo(true);
    }

    @Test
    void removingTheLastReactionClearsTheMapAndFlag() {
        ChatMessageAvro event = reactionEvent("alice");
        event.setReactions(java.util.Map.of());
        event.setIsReacted(false);
        prepareReaction(event);

        consumer.handleDbPersistence(List.of(event));

        var update = org.mockito.ArgumentCaptor.forClass(Update.class);
        verify(bulkOps).upsert(any(Query.class), update.capture());
        var fields = (org.bson.Document) update.getValue().getUpdateObject().get("$set");
        org.assertj.core.api.Assertions.assertThat(fields.get("reactions")).isEqualTo(java.util.Map.of());
        org.assertj.core.api.Assertions.assertThat(fields.get("isReacted")).isEqualTo(false);
    }

    @Test
    void mongoFailurePropagatesForKafkaRetry() {
        ChatMessageAvro event = reactionEvent("alice");
        prepareReaction(event);
        var unavailable = new org.springframework.dao.DataAccessResourceFailureException("MongoDB unavailable");
        when(bulkOps.execute()).thenThrow(unavailable);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> consumer.handleDbPersistence(List.of(event)))
                .isSameAs(unavailable);
    }

    @Test
    void dltRecoveryPersistsReactionsInTheMessageDocument() {
        ChatMessageAvro event = reactionEvent("alice");
        prepareReaction(event);

        consumer.handleDltPersistence(event);

        var update = org.mockito.ArgumentCaptor.forClass(Update.class);
        verify(mongoTemplate).upsert(any(Query.class), update.capture(), eq(ChatMessage.class));
        var fields = (org.bson.Document) update.getValue().getUpdateObject().get("$set");
        org.assertj.core.api.Assertions.assertThat(fields.get("reactions")).isEqualTo(java.util.Map.of("alice", "HEART"));
    }

    private ChatMessageAvro reactionEvent(String actor) {
        ChatMessageAvro event = new ChatMessageAvro();
        event.setId("message-1");
        event.setEventId("event-1");
        event.setMessageType(MessageType.CHAT.name());
        event.setActionType(ActionType.REACT.name());
        event.setSender("alice");
        event.setRecipient("bob");
        event.setActionBy(actor);
        event.setReactions(java.util.Map.of(actor, "HEART"));
        event.setIsReacted(true);
        return event;
    }

    private void prepareReaction(ChatMessageAvro event) {
        ChatMessage entity = new ChatMessage();
        entity.setId(event.getId());
        entity.setSender(event.getSender());
        entity.setRecipient(event.getRecipient());
        entity.setReactions(event.getReactions());
        entity.setReacted(event.getIsReacted());
        when(messageMapper.toEntity(event)).thenReturn(entity);
        org.mockito.Mockito.lenient().when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, ChatMessage.class))
                .thenReturn(bulkOps);
    }
}
