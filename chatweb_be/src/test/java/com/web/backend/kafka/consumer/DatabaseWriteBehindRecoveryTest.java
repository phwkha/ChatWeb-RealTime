package com.web.backend.kafka.consumer;

import com.mongodb.bulk.BulkWriteError;
import com.web.backend.common.ActionType;
import com.web.backend.kafka.avro.ChatMessageAvro;
import com.web.backend.mapper.MessageMapper;
import com.web.backend.model.mongodb.ChatMessage;
import org.bson.BsonDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.BulkOperationException;
import org.springframework.data.mongodb.core.BulkOperations;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DatabaseWriteBehindRecoveryTest {
    @Mock MongoTemplate mongoTemplate;
    @Mock MessageMapper mapper;
    @Mock BulkOperations bulk;
    @InjectMocks DatabaseWriteBehindConsumer consumer;

    @BeforeEach
    void setUp() {
        lenient().when(mongoTemplate.bulkOps(BulkOperations.BulkMode.UNORDERED, ChatMessage.class)).thenReturn(bulk);
        lenient().when(mapper.toEntity(any(ChatMessageAvro.class))).thenAnswer(invocation -> {
            ChatMessageAvro event = invocation.getArgument(0);
            ChatMessage entity = new ChatMessage();
            entity.setId(event.getId());
            entity.setContent(event.getContent());
            return entity;
        });
    }

    @ParameterizedTest
    @EnumSource(ActionType.class)
    void individualRetryFailurePropagatesForEveryAction(ActionType action) {
        var event = event("message-1", action);
        doThrow(bulkFailure(0, 121)).when(bulk).execute();
        var outage = failIndividualWrite(action);

        assertThatThrownBy(() -> consumer.handleDbPersistence(List.of(event))).isSameAs(outage);
    }

    @ParameterizedTest
    @EnumSource(ActionType.class)
    void dltFailurePropagatesForEveryAction(ActionType action) {
        var outage = failIndividualWrite(action);

        assertThatThrownBy(() -> consumer.handleDltPersistence(event("message-1", action))).isSameAs(outage);
    }

    @Test
    void successfulIndividualRetryDoesNotRepeatUnrelatedSuccessfulWrites() {
        doThrow(bulkFailure(1, 121)).when(bulk).execute();

        consumer.handleDbPersistence(List.of(event("already-saved", ActionType.CREATE),
                event("failed", ActionType.EDIT), event("also-saved", ActionType.REACT)));

        verify(mongoTemplate).upsert(argThat(query -> query.getQueryObject().getString("_id").equals("failed")),
                any(Update.class), eq(ChatMessage.class));
        verify(mongoTemplate, never()).insert(any(ChatMessage.class));
        verify(mongoTemplate).bulkOps(BulkOperations.BulkMode.UNORDERED, ChatMessage.class);
        verifyNoMoreInteractions(mongoTemplate);
    }

    @Test
    void unknownBulkErrorsAreNotAcknowledged() {
        BulkOperationException failure = mock(BulkOperationException.class);
        when(failure.getErrors()).thenReturn(List.of());
        when(bulk.execute()).thenThrow(failure);

        assertThatThrownBy(() -> consumer.handleDbPersistence(List.of(event("message-1", ActionType.EDIT))))
                .isSameAs(failure);
    }

    @Test
    void invalidBulkErrorIndexIsNotAcknowledged() {
        var failure = bulkFailure(3, 121);
        when(bulk.execute()).thenThrow(failure);

        assertThatThrownBy(() -> consumer.handleDbPersistence(List.of(event("message-1", ActionType.EDIT))))
                .isSameAs(failure);
    }

    @Test
    void duplicateCreateInBulkDoesNotHideAnotherFailedMutation() {
        var failure = mock(BulkOperationException.class);
        when(failure.getErrors()).thenReturn(List.of(
                new BulkWriteError(11000, "Duplicate create", new BsonDocument(), 0),
                new BulkWriteError(121, "Mutation failed", new BsonDocument(), 1)));
        when(bulk.execute()).thenThrow(failure);
        var outage = failIndividualWrite(ActionType.EDIT);

        assertThatThrownBy(() -> consumer.handleDbPersistence(List.of(
                event("duplicate", ActionType.CREATE), event("failed", ActionType.EDIT)))).isSameAs(outage);
        verify(mongoTemplate, never()).insert(any(ChatMessage.class));
    }

    @Test
    void duplicateCreateIsSafeToDeliverAgain() {
        doThrow(bulkFailure(0, 121)).when(bulk).execute();
        when(mongoTemplate.insert(any(ChatMessage.class))).thenThrow(new DuplicateKeyException("Existing _id"));

        assertThatCode(() -> consumer.handleDbPersistence(List.of(event("existing", ActionType.CREATE))))
                .doesNotThrowAnyException();
        assertThatCode(() -> consumer.handleDltPersistence(event("existing", ActionType.CREATE)))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @EnumSource(value = ActionType.class, names = {"EDIT", "REVOKE", "REACT"})
    void duplicateKeyOnAnUpdateIsNotMistakenForSuccessfulPersistence(ActionType action) {
        doThrow(bulkFailure(0, 11000)).when(bulk).execute();
        var failure = new DuplicateKeyException("Update conflict");
        when(mongoTemplate.upsert(any(Query.class), any(Update.class), eq(ChatMessage.class))).thenThrow(failure);

        assertThatThrownBy(() -> consumer.handleDbPersistence(List.of(event("message-1", action)))).isSameAs(failure);
        assertThatThrownBy(() -> consumer.handleDltPersistence(event("message-1", action))).isSameAs(failure);
    }

    @Test
    void unindexedDuplicateExceptionChecksTheRemainingOperations() {
        when(bulk.execute()).thenThrow(new DuplicateKeyException("Duplicate in batch"));
        when(mongoTemplate.insert(any(ChatMessage.class))).thenThrow(new DuplicateKeyException("Existing _id"));
        var outage = failIndividualWrite(ActionType.EDIT);

        assertThatThrownBy(() -> consumer.handleDbPersistence(List.of(
                event("existing", ActionType.CREATE), event("failed", ActionType.EDIT)))).isSameAs(outage);
    }

    private DataAccessResourceFailureException failIndividualWrite(ActionType action) {
        var outage = new DataAccessResourceFailureException("MongoDB unavailable");
        if (action == ActionType.CREATE) when(mongoTemplate.insert(any(ChatMessage.class))).thenThrow(outage);
        else when(mongoTemplate.upsert(any(Query.class), any(Update.class), eq(ChatMessage.class))).thenThrow(outage);
        return outage;
    }

    private BulkOperationException bulkFailure(int index, int code) {
        var failure = mock(BulkOperationException.class);
        when(failure.getErrors()).thenReturn(List.of(new BulkWriteError(code, "Write failed", new BsonDocument(), index)));
        return failure;
    }

    private ChatMessageAvro event(String id, ActionType action) {
        var event = new ChatMessageAvro();
        event.setId(id);
        event.setMessageType("CHAT");
        event.setActionType(action.name());
        return event;
    }
}
