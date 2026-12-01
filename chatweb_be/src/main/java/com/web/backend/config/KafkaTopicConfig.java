package com.web.backend.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class KafkaTopicConfig {

    public static final String CHAT_SAVE_DLT_SUFFIX_STRING = "-save-dlt";
    public static final String CHAT_SAVE_PARKING_SUFFIX_STRING = "-save-parking";
    private static final String UNLIMITED_RETENTION_STRING = "-1";

    @Value("${spring.kafka.topic.chat.messages}")
    private String chatMessagesTopic;

    @Value("${spring.kafka.topic.chat.system-messages}")
    private String systemMessagesTopic;

    @Value("${spring.kafka.topic.email.email-topic}")
    private String emailTopic;

    @Value("${spring.kafka.topic.email.broadcast-topic}")
    private String emailBroadcastTopic;

    @Value("${spring.kafka.topic.email.bulk-topic}")
    private String bulkEmailTopic;

    @Value("${spring.kafka.topic.friend.friend-topic}")
    private String friendTopic;

    @Value("${spring.kafka.topic.update-message.update}")
    private String updateMessageTopic;

    @Bean
    public NewTopic chatMessagesTopicBean() {
        return TopicBuilder.name(chatMessagesTopic)
                .partitions(12)
                .replicas(2)
                .build();
    }

    @Bean
    public NewTopic systemMessagesTopicBean() {
        return TopicBuilder.name(systemMessagesTopic)
                .partitions(6)
                .replicas(2)
                .build();
    }

    @Bean
    public NewTopic friendTopicBean() {
        return TopicBuilder.name(friendTopic)
                .partitions(6)
                .replicas(2)
                .build();
    }

    @Bean
    public NewTopic emailTopicBean() {
        return TopicBuilder.name(emailTopic)
                .partitions(3)
                .replicas(2)
                .build();
    }

    @Bean
    public NewTopic emailBroadcastTopicBean() {
        return TopicBuilder.name(emailBroadcastTopic)
                .partitions(3)
                .replicas(2)
                .build();
    }

    @Bean
    public NewTopic bulkEmailTopicBean() {
        return TopicBuilder.name(bulkEmailTopic)
                .partitions(6)
                .replicas(2)
                .build();
    }

    @Bean
    public NewTopic chatMessagesDltTopicBean() {
        return persistenceRecoveryTopic(chatMessagesTopic + CHAT_SAVE_DLT_SUFFIX_STRING);
    }

    @Bean
    public NewTopic chatMessagesParkingTopicBean() {
        return persistenceRecoveryTopic(chatMessagesTopic + CHAT_SAVE_PARKING_SUFFIX_STRING);
    }

    private NewTopic persistenceRecoveryTopic(String name) {
        return TopicBuilder.name(name)
                .partitions(12)
                .replicas(2)
                .config(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_DELETE)
                .config(TopicConfig.RETENTION_MS_CONFIG, UNLIMITED_RETENTION_STRING)
                .config(TopicConfig.RETENTION_BYTES_CONFIG, UNLIMITED_RETENTION_STRING)
                .build();
    }

    @Bean
    public NewTopic updateMessageTopicBean() {
        return TopicBuilder.name(updateMessageTopic)
                .partitions(6)
                .replicas(2)
                .build();
    }
}
