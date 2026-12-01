package com.web.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.response.ChatMessageResponse;
import com.web.backend.exception.custom.MessageProcessingException;
import com.web.backend.kafka.avro.ChatMessageAvro;
import com.web.backend.kafka.consumer.ChatConsumer;
import com.web.backend.kafka.consumer.EmailConsumer;
import com.web.backend.kafka.payload.EmailPayload;
import com.web.backend.mapper.MessageMapper;
import com.web.backend.service.ConsumerDeduplicationService.Status;

@Testcontainers
class ConsumerDeduplicationIntegrationTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withExposedPorts(6379);

    private LettuceConnectionFactory connectionFactory;
    private StringRedisTemplate redis;
    private ThreadPoolTaskScheduler scheduler;
    private ConsumerDeduplicationService service;

    @BeforeEach
    void setUp() {
        connectionFactory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
        try (var connection = connectionFactory.getConnection()) {
            connection.serverCommands().flushDb();
        }
        scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.initialize();
        service = new ConsumerDeduplicationService(redis, scheduler);

        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("i18n/messages");
        messages.setDefaultEncoding("UTF-8");
        Translator.setStaticMessageSource(messages);
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdown();
        connectionFactory.destroy();
    }

    @Test
    void anInFlightClaimIsBusyAndOnlySuccessfulWorkIsCompleted() {
        var claim = service.tryAcquire("email", "event", Duration.ofSeconds(5));
        assertThat(claim.status()).isEqualTo(Status.ACQUIRED);
        assertThat(redis.opsForValue().get(claim.key())).startsWith("PROCESSING:");
        assertThat(service.tryAcquire("email", "event", Duration.ofSeconds(5)).status()).isEqualTo(Status.BUSY);

        service.markCompleted(claim, Duration.ofMinutes(10));

        assertThat(service.tryAcquire("email", "event", Duration.ofSeconds(5)).status())
                .isEqualTo(Status.COMPLETED);
        assertThat(redis.getExpire(claim.key(), TimeUnit.SECONDS)).isBetween(590L, 600L);
        service.release(claim);
        assertThat(redis.opsForValue().get(claim.key())).isEqualTo("COMPLETED");
    }

    @Test
    void aCrashedWorkersClaimExpiresAndStaleOwnerCannotChangeTheNewClaim() {
        var crashed = service.tryAcquire("email", "event", Duration.ofMillis(300));
        await().pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(5))
                .until(() -> !Boolean.TRUE.equals(redis.hasKey(crashed.key())));

        var recovered = service.tryAcquire("email", "event", Duration.ofSeconds(5));
        assertThat(recovered.status()).isEqualTo(Status.ACQUIRED);
        assertThat(recovered.token()).isNotEqualTo(crashed.token());
        assertThrows(MessageProcessingException.class,
                () -> service.markCompleted(crashed, Duration.ofMinutes(10)));

        service.release(crashed);
        assertThat(redis.opsForValue().get(recovered.key())).isEqualTo(recovered.token());
        service.markCompleted(recovered, Duration.ofMinutes(10));
        assertThat(redis.opsForValue().get(recovered.key())).isEqualTo("COMPLETED");
    }

    @Test
    void concurrentDeliveriesHaveExactlyOneOwner() {
        try (var executor = Executors.newFixedThreadPool(8)) {
            List<CompletableFuture<Status>> attempts = java.util.stream.IntStream.range(0, 16)
                    .mapToObj(index -> CompletableFuture.supplyAsync(
                            () -> service.tryAcquire("email", "event", Duration.ofSeconds(10)).status(), executor))
                    .toList();
            assertThat(attempts.stream().map(CompletableFuture::join).toList())
                    .filteredOn(status -> status == Status.ACQUIRED).hasSize(1);
        }
    }

    @Test
    void failureReleasesTheClaimAndRedeliveryCanFinish() {
        RuntimeException failure = new RuntimeException("SMTP unavailable");
        assertThat(assertThrows(RuntimeException.class,
                () -> service.executeOnce("email", "event", Duration.ofHours(24), () -> {
                    throw failure;
                }))).isSameAs(failure);
        assertThat(redis.hasKey("kafka:dedup:v2:email:event")).isFalse();

        AtomicInteger sent = new AtomicInteger();
        assertThat(service.executeOnce("email", "event", Duration.ofHours(24), sent::incrementAndGet)).isTrue();
        assertThat(service.executeOnce("email", "event", Duration.ofHours(24), sent::incrementAndGet)).isFalse();
        assertThat(sent.get()).isEqualTo(1);
    }

    @Test
    void completionIsWrittenAfterTheSideEffectAndBusyCopiesAreRetried() {
        service.executeOnce("email", "event", Duration.ofHours(24), () -> {
            assertThat(redis.opsForValue().get("kafka:dedup:v2:email:event")).startsWith("PROCESSING:");
            assertThrows(MessageProcessingException.class,
                    () -> service.executeOnce("email", "event", Duration.ofHours(24), () -> {
                        throw new AssertionError("A busy copy must not execute");
                    }));
        });
        assertThat(redis.opsForValue().get("kafka:dedup:v2:email:event")).isEqualTo("COMPLETED");
    }

    @Test
    void slowWorkRenewsItsLeaseUntilCompletion() throws Exception {
        ReflectionTestUtils.setField(service, "processingTtl", Duration.ofMillis(500));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<Boolean> work = CompletableFuture.supplyAsync(
                () -> service.executeOnce("email", "slow", Duration.ofHours(24), () -> {
                    started.countDown();
                    if (!finish.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Test did not release the email operation");
                    }
                }));
        try {
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            await().pollInterval(Duration.ofMillis(50)).during(Duration.ofMillis(1500))
                    .atMost(Duration.ofSeconds(4))
                    .until(() -> Boolean.TRUE.equals(redis.hasKey("kafka:dedup:v2:email:slow")));
            assertThat(service.tryAcquire("email", "slow", Duration.ofMillis(500)).status()).isEqualTo(Status.BUSY);
        } finally {
            finish.countDown();
            work.get(5, TimeUnit.SECONDS);
        }
        assertThat(redis.opsForValue().get("kafka:dedup:v2:email:slow")).isEqualTo("COMPLETED");
    }

    @Test
    void acknowledgementFailureRetainsCompletionAndDoesNotSendTheEmailAgain() {
        EmailService emailService = mock(EmailService.class);
        EmailConsumer consumer = new EmailConsumer(emailService, service);
        EmailPayload event = EmailPayload.createOtpEvent("user@example.com", "User", "123456");
        Acknowledgment firstAck = mock(Acknowledgment.class);
        doThrow(new IllegalStateException("Commit failed")).when(firstAck).acknowledge();

        assertThrows(IllegalStateException.class, () -> consumer.consumeEmailTask(event, firstAck));
        assertThat(redis.opsForValue().get("kafka:dedup:v2:email:" + event.eventId())).isEqualTo("COMPLETED");

        Acknowledgment redeliveryAck = mock(Acknowledgment.class);
        consumer.consumeEmailTask(event, redeliveryAck);
        verify(emailService, times(1)).sendOtpEmail("user@example.com", "User", "123456");
        verify(redeliveryAck).acknowledge();
    }

    @Test
    void aBusyEmailIsNotSentOrAcknowledged() {
        EmailService emailService = mock(EmailService.class);
        EmailConsumer consumer = new EmailConsumer(emailService, service);
        EmailPayload event = EmailPayload.createTextEvent("user@example.com", "Subject", "Body");
        Acknowledgment ack = mock(Acknowledgment.class);
        service.tryAcquire("email", event.eventId(), Duration.ofSeconds(5));

        assertThrows(MessageProcessingException.class, () -> consumer.consumeEmailTask(event, ack));

        verifyNoInteractions(emailService, ack);
    }

    @ParameterizedTest
    @ValueSource(strings = { "EDIT", "REACT" })
    void distinctActionsOnTheSameMessageAreDeliveredButReplayedEventsAreSkipped(String action) throws Exception {
        WebSocketRoutingService routing = mock(WebSocketRoutingService.class);
        MessageMapper mapper = mock(MessageMapper.class);
        when(mapper.avroToResponse(any())).thenReturn(ChatMessageResponse.builder()
                .id("message-1").sender("alice").recipient("bob").build());
        ChatConsumer consumer = new ChatConsumer(mock(SimpMessagingTemplate.class), mapper, routing, service);
        ChatMessageAvro first = chatEvent(action);
        ChatMessageAvro second = chatEvent(action);

        consumer.listenChatMessages(first, "alice_bob");
        consumer.listenChatMessages(second, "alice_bob");
        consumer.listenChatMessages(first, "alice_bob");

        verify(routing, times(2)).routeMessage(eq("bob"), eq("/queue/notifications"), any());
    }

    @Test
    void oldChatEventsWithoutAnIdentityAreDeliveredWithoutFalseDuplicateDetection() throws Exception {
        WebSocketRoutingService routing = mock(WebSocketRoutingService.class);
        MessageMapper mapper = mock(MessageMapper.class);
        when(mapper.avroToResponse(any())).thenReturn(ChatMessageResponse.builder()
                .id("message-1").sender("alice").recipient("bob").build());
        ChatConsumer consumer = new ChatConsumer(mock(SimpMessagingTemplate.class), mapper, routing, service);
        ChatMessageAvro first = chatEvent("EDIT");
        first.setEventId(null);
        ChatMessageAvro second = chatEvent("EDIT");
        second.setEventId(null);

        consumer.listenChatMessages(first, "alice_bob");
        consumer.listenChatMessages(second, "alice_bob");

        verify(routing, times(2)).routeMessage(eq("bob"), eq("/queue/notifications"), any());
    }

    @Test
    void slowOrFailedPersistenceDoesNotBlockRealtimeReactionDelivery() throws Exception {
        WebSocketRoutingService routing = mock(WebSocketRoutingService.class);
        MessageMapper mapper = mock(MessageMapper.class);
        when(mapper.avroToResponse(any())).thenAnswer(invocation -> ChatMessageResponse.builder()
                .id("message-1").sender("alice").recipient("bob").build());
        when(mapper.toEntity(any(ChatMessageAvro.class))).thenReturn(new com.web.backend.model.mongodb.ChatMessage());
        var mongo = mock(org.springframework.data.mongodb.core.MongoTemplate.class);
        var bulk = mock(org.springframework.data.mongodb.core.BulkOperations.class);
        when(mongo.bulkOps(org.springframework.data.mongodb.core.BulkOperations.BulkMode.UNORDERED,
                com.web.backend.model.mongodb.ChatMessage.class)).thenReturn(bulk);
        var database = new com.web.backend.kafka.consumer.DatabaseWriteBehindConsumer(mongo, mapper);
        ChatConsumer push = new ChatConsumer(mock(SimpMessagingTemplate.class), mapper, routing, service);
        ChatMessageAvro event = chatEvent("REACT");
        event.setMessageType("CHAT");
        event.setActionBy("alice");
        event.setReactions(java.util.Map.of("alice", "HEART"));
        CountDownLatch saving = new CountDownLatch(1);
        CountDownLatch finishSaving = new CountDownLatch(1);
        var unavailable = new IllegalStateException("MongoDB unavailable");
        when(bulk.execute()).thenAnswer(invocation -> {
            saving.countDown();
            if (!finishSaving.await(5, TimeUnit.SECONDS)) throw new AssertionError("Database task was not released");
            throw unavailable;
        });
        try (var executor = Executors.newSingleThreadExecutor()) {
            var persistence = executor.submit(() -> database.handleDbPersistence(List.of(event)));
            try {
                assertThat(saving.await(5, TimeUnit.SECONDS)).isTrue();
                push.listenChatMessages(event, "alice_bob");
                verify(routing).routeMessage(eq("alice"), eq("/queue/notifications"), any());
                verify(routing).routeMessage(eq("bob"), eq("/queue/notifications"), any());
            } finally {
                finishSaving.countDown();
            }
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> persistence.get(5, TimeUnit.SECONDS))
                    .hasCause(unavailable);
        }
        push.listenChatMessages(event, "alice_bob");
        verify(routing, times(1)).routeMessage(eq("alice"), eq("/queue/notifications"), any());
        verify(routing, times(1)).routeMessage(eq("bob"), eq("/queue/notifications"), any());
    }

    @Test
    void legacyMarkersAndOtherConsumerNamesDoNotSuppressNewClaims() {
        redis.opsForValue().set("kafka:dedup:email:event", "COMPLETED");
        assertThat(service.tryAcquire("email", "event", Duration.ofSeconds(5)).status()).isEqualTo(Status.ACQUIRED);
        assertThat(service.tryAcquire("friend_push", "event", Duration.ofSeconds(5)).status())
                .isEqualTo(Status.ACQUIRED);
    }

    private ChatMessageAvro chatEvent(String action) {
        ChatMessageAvro event = new ChatMessageAvro();
        event.setId("message-1");
        event.setEventId(UUID.randomUUID().toString());
        event.setActionType(action);
        event.setActionBy("alice");
        event.setSender("alice");
        event.setRecipient("bob");
        return event;
    }
}
