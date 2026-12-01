package com.web.backend.config;

import org.apache.kafka.common.config.TopicConfig;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class KafkaTopicConfigTest {
    @Test
    void bulkEmailTopicsSeparateDispatchFromParallelDelivery() {
        var config = new KafkaTopicConfig();
        ReflectionTestUtils.setField(config, "emailBroadcastTopic", "email-broadcast-requests");
        ReflectionTestUtils.setField(config, "bulkEmailTopic", "email-bulk-messages");
        assertThat(config.emailBroadcastTopicBean().numPartitions()).isEqualTo(3);
        assertThat(config.bulkEmailTopicBean().numPartitions()).isEqualTo(6);
        assertThat(config.bulkEmailTopicBean().replicationFactor()).isEqualTo((short) 2);
    }

    @Test
    void recoveryTopicsKeepAllEventsUntilExplicitCleanup() {
        var config = new KafkaTopicConfig();
        ReflectionTestUtils.setField(config, "chatMessagesTopic", "chat-messages");
        var dlt = config.chatMessagesDltTopicBean();
        var parking = config.chatMessagesParkingTopicBean();

        assertThat(dlt.name()).isEqualTo("chat-messages-save-dlt");
        assertThat(parking.name()).isEqualTo("chat-messages-save-parking");
        for (var topic : java.util.List.of(dlt, parking)) {
            assertThat(topic.numPartitions()).isEqualTo(12);
            assertThat(topic.replicationFactor()).isEqualTo((short) 2);
            assertThat(topic.configs()).containsEntry(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_DELETE)
                    .containsEntry(TopicConfig.RETENTION_MS_CONFIG, "-1")
                    .containsEntry(TopicConfig.RETENTION_BYTES_CONFIG, "-1");
        }
    }
}
