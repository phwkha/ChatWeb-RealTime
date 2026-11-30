package com.web.backend.kafka.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import com.web.backend.kafka.avro.ChatMessageAvro;
import com.web.backend.kafka.payload.EmailPayload;
import com.web.backend.kafka.payload.FriendPayload;
import com.web.backend.kafka.payload.UpdateMessagePayload;
import com.web.backend.service.ConsumerDeduplicationService;

class ConsumerRetryPolicyTest {

    @ParameterizedTest
    @MethodSource("consumers")
    void retryWindowAllowsACrashedWorkersLeaseToExpireAndUsesTheRightSerializer(
            Class<?> consumer, String method, Class<?> payload, String template, String partitions) throws Exception {
        var listener = java.util.Arrays.stream(consumer.getMethods())
                .filter(candidate -> candidate.getName().equals(method) && candidate.getParameterTypes()[0] == payload)
                .findFirst().orElseThrow();
        RetryableTopic policy = listener.getAnnotation(RetryableTopic.class);
        assertThat(policy.kafkaTemplate()).isEqualTo(template);
        assertThat(policy.numPartitions()).isEqualTo(partitions);

        long retryWindow = 0;
        long delay = policy.backoff().delay();
        for (int attempt = 1; attempt < Integer.parseInt(policy.attempts()); attempt++) {
            retryWindow += delay;
            if (policy.backoff().multiplier() > 1) {
                delay = Math.min(policy.backoff().maxDelay(), (long) (delay * policy.backoff().multiplier()));
            }
        }
        var service = new ConsumerDeduplicationService(mock(StringRedisTemplate.class), mock(TaskScheduler.class));
        Duration lease = (Duration) ReflectionTestUtils.getField(service, "processingTtl");
        assertThat(retryWindow).isGreaterThan(lease.toMillis());
    }

    static Stream<Arguments> consumers() {
        return Stream.of(
                Arguments.of(ChatConsumer.class, "listenChatMessages", ChatMessageAvro.class,
                        "avroChatKafkaTemplate", "12"),
                Arguments.of(FriendConsumer.class, "listenFriendNotifications", FriendPayload.class,
                        "kafkaTemplate", "6"),
                Arguments.of(UpdateMessageConsumer.class, "handleMessageUpdates", UpdateMessagePayload.class,
                        "kafkaTemplate", "6"),
                Arguments.of(EmailConsumer.class, "consumeEmailTask", EmailPayload.class,
                        "kafkaTemplate", "3"));
    }
}
