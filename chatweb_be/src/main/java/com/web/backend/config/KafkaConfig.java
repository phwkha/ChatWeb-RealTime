package com.web.backend.config;

import com.web.backend.kafka.avro.ChatMessageAvro;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.classify.BinaryExceptionClassifier;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RetryListener;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.util.backoff.FixedBackOff;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Configuration
@RequiredArgsConstructor
@Slf4j(topic = "KAFKA-CONFIG")
public class KafkaConfig {

    private static final String EARLIEST_STRING = "earliest";
    private static final String BATCH_STAGE_STRING = "batch";
    private static final String DLT_STAGE_STRING = "dlt";
    private static final String STAGE_TAG_STRING = "stage";
    private static final String PERSISTENCE_STAGE_TAG_STRING = "persistence_stage";
    private static final String DELIVERY_FAILURE_METRIC_STRING = "chat.persistence.delivery.failures";
    private static final String RECOVERY_METRIC_STRING = "chat.persistence.recoveries";
    private static final String RECOVERY_FAILURE_METRIC_STRING = "chat.persistence.recovery.failures";

    private final MeterRegistry meterRegistry;

    @Value("${spring.kafka.bootstrap-servers:localhost:9092}")
    private String bootstrapServers;

    @Value("${spring.kafka.properties.schema.registry.url:http://localhost:8081}")
    private String schemaRegistryUrl;

    @Value("${spring.kafka.topic.chat.messages}")
    private String chatMessagesTopic;

    @Bean
    public ProducerFactory<String, ChatMessageAvro> avroChatProducerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, KafkaAvroSerializer.class);
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "snappy");
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put("schema.registry.url", schemaRegistryUrl);
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    public KafkaTemplate<String, ChatMessageAvro> avroChatKafkaTemplate() {
        return new KafkaTemplate<>(avroChatProducerFactory());
    }

    @Bean
    @Primary
    public ProducerFactory<String, Object> jsonProducerFactory() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "snappy");
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        return new DefaultKafkaProducerFactory<>(props);
    }

    @Bean
    @Primary
    public KafkaTemplate<String, Object> kafkaTemplate() {
        return new KafkaTemplate<>(jsonProducerFactory());
    }


    @Bean
    public ConsumerFactory<String, ChatMessageAvro> realtimeChatConsumerFactory() {
        Map<String, Object> props = baseAvroConsumerProps();
        props.put(ConsumerConfig.FETCH_MIN_BYTES_CONFIG, 1);
        props.put(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, 200);
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 50);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 60000);
        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public ConsumerFactory<String, ChatMessageAvro> batchChatConsumerFactory() {
        Map<String, Object> props = baseAvroConsumerProps();
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, EARLIEST_STRING);
        props.put(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, 500);
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 200);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 300000);
        DefaultKafkaConsumerFactory<String, ChatMessageAvro> factory = new DefaultKafkaConsumerFactory<>(props);
        factory.addListener(new MicrometerConsumerListener<>(meterRegistry,
                List.of(Tag.of(PERSISTENCE_STAGE_TAG_STRING, BATCH_STAGE_STRING))));
        return factory;
    }

    @Bean
    public ConsumerFactory<String, ChatMessageAvro> dltChatConsumerFactory() {
        Map<String, Object> props = baseAvroConsumerProps();
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, EARLIEST_STRING);
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 300000);
        DefaultKafkaConsumerFactory<String, ChatMessageAvro> factory = new DefaultKafkaConsumerFactory<>(props);
        factory.addListener(new MicrometerConsumerListener<>(meterRegistry,
                List.of(Tag.of(PERSISTENCE_STAGE_TAG_STRING, DLT_STAGE_STRING))));
        return factory;
    }

    @Bean
    public ConsumerFactory<String, Object> jsonConsumerFactory() {
        Map<String, Object> props = baseJsonConsumerProps();
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 50);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 60000);
        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public ConsumerFactory<String, Object> emailConsumerFactory() {
        Map<String, Object> props = baseJsonConsumerProps();
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 10);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 300000);
        return new DefaultKafkaConsumerFactory<>(props);
    }

    @Bean
    public ConsumerFactory<String, Object> bulkEmailConsumerFactory() {
        Map<String, Object> props = baseJsonConsumerProps();
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, EARLIEST_STRING);
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1);
        props.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 300000);
        return new DefaultKafkaConsumerFactory<>(props);
    }


    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, ChatMessageAvro> chatAvroListenerContainerFactory(
            DefaultErrorHandler commonKafkaErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, ChatMessageAvro> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(realtimeChatConsumerFactory());
        factory.setConcurrency(4);
        factory.setCommonErrorHandler(commonKafkaErrorHandler);
        return factory;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, ChatMessageAvro> batchChatAvroListenerContainerFactory(
            DefaultErrorHandler batchChatAvroErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, ChatMessageAvro> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(batchChatConsumerFactory());
        factory.setBatchListener(true);
        factory.setConcurrency(2);
        factory.setCommonErrorHandler(batchChatAvroErrorHandler);
        return factory;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, ChatMessageAvro> dltChatAvroListenerContainerFactory(
            DefaultErrorHandler dltErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, ChatMessageAvro> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(dltChatConsumerFactory());
        factory.setConcurrency(2);
        factory.setCommonErrorHandler(dltErrorHandler);
        return factory;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object> jsonKafkaListenerContainerFactory(
            DefaultErrorHandler commonKafkaErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(jsonConsumerFactory());
        factory.setConcurrency(2);
        factory.setCommonErrorHandler(commonKafkaErrorHandler);
        return factory;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object> emailKafkaListenerContainerFactory(
            DefaultErrorHandler commonKafkaErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(emailConsumerFactory());
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        factory.setCommonErrorHandler(commonKafkaErrorHandler);
        return factory;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, Object> bulkEmailKafkaListenerContainerFactory(
            DefaultErrorHandler commonKafkaErrorHandler) {
        ConcurrentKafkaListenerContainerFactory<String, Object> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(bulkEmailConsumerFactory());
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        factory.setCommonErrorHandler(commonKafkaErrorHandler);
        return factory;
    }


    @Bean
    public DefaultErrorHandler commonKafkaErrorHandler() {
        FixedBackOff backOff = new FixedBackOff(1000L, 3L);
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(backOff);
        errorHandler.addNotRetryableExceptions(
                SerializationException.class,
                RecordTooLargeException.class,
                IllegalArgumentException.class);
        return errorHandler;
    }

    @Bean
    public DefaultErrorHandler batchChatAvroErrorHandler(KafkaTemplate<String, ChatMessageAvro> avroChatKafkaTemplate) {
        DeadLetterPublishingRecoverer recoverer = persistenceRecoverer(avroChatKafkaTemplate,
                KafkaTopicConfig.CHAT_SAVE_DLT_SUFFIX_STRING);
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(500L, 4L));
        errorHandler.setRetryListeners(persistenceRetryListener(BATCH_STAGE_STRING));
        errorHandler.addNotRetryableExceptions(
                SerializationException.class,
                RecordTooLargeException.class);
        return errorHandler;
    }

    @Bean
    public DefaultErrorHandler dltErrorHandler(KafkaTemplate<String, ChatMessageAvro> avroChatKafkaTemplate) {
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                persistenceRecoverer(avroChatKafkaTemplate, KafkaTopicConfig.CHAT_SAVE_PARKING_SUFFIX_STRING),
                new FixedBackOff(5000L, 5L));
        BinaryExceptionClassifier transientFailures = new BinaryExceptionClassifier(Map.of(
                DataAccessResourceFailureException.class, true,
                TransientDataAccessException.class, true,
                RecoverableDataAccessException.class, true,
                com.mongodb.MongoSocketException.class, true,
                com.mongodb.MongoTimeoutException.class, true), false);
        transientFailures.setTraverseCauses(true);
        errorHandler.setBackOffFunction((record, failure) -> transientFailures.classify(failure)
                ? new FixedBackOff(5000L, FixedBackOff.UNLIMITED_ATTEMPTS)
                : null);
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class);
        errorHandler.setRetryListeners(persistenceRetryListener(DLT_STAGE_STRING));
        return errorHandler;
    }


    private Map<String, Object> baseAvroConsumerProps() {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ErrorHandlingDeserializer.KEY_DESERIALIZER_CLASS, StringDeserializer.class);
        props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, KafkaAvroDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        props.put("schema.registry.url", schemaRegistryUrl);
        props.put(KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true);

        props.put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, CooperativeStickyAssignor.class.getName());
        props.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 45000);
        props.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 15000);
        return props;
    }

    private Map<String, Object> baseJsonConsumerProps() {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ErrorHandlingDeserializer.KEY_DESERIALIZER_CLASS, StringDeserializer.class);
        props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, JsonDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        props.put(JsonDeserializer.TRUSTED_PACKAGES, "*");

        props.put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, CooperativeStickyAssignor.class.getName());
        props.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 45000);
        props.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 15000);
        return props;
    }

    private DeadLetterPublishingRecoverer persistenceRecoverer(
            KafkaTemplate<String, ChatMessageAvro> template, String suffix) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, failure) -> new TopicPartition(chatMessagesTopic + suffix, record.partition()));
        recoverer.setFailIfSendResultIsError(true);
        return recoverer;
    }

    private RetryListener persistenceRetryListener(String stage) {
        var deliveryFailures = meterRegistry.counter(DELIVERY_FAILURE_METRIC_STRING, STAGE_TAG_STRING, stage);
        var recoveries = meterRegistry.counter(RECOVERY_METRIC_STRING, STAGE_TAG_STRING, stage);
        var recoveryFailures = meterRegistry.counter(RECOVERY_FAILURE_METRIC_STRING, STAGE_TAG_STRING, stage);
        return new RetryListener() {
            @Override
            public void failedDelivery(ConsumerRecord<?, ?> record, Exception failure, int attempt) {
                deliveryFailures.increment();
            }

            @Override
            public void failedDelivery(ConsumerRecords<?, ?> records, Exception failure, int attempt) {
                deliveryFailures.increment(records.count());
            }

            @Override
            public void recovered(ConsumerRecord<?, ?> record, Exception failure) {
                recoveries.increment();
                log.error("Chat persistence event retained for recovery [stage={}, topic={}, partition={}, offset={}]",
                        stage, record.topic(), record.partition(), record.offset(), failure);
            }

            @Override
            public void recovered(ConsumerRecords<?, ?> records, Exception failure) {
                recoveries.increment(records.count());
            }

            @Override
            public void recoveryFailed(ConsumerRecord<?, ?> record, Exception original, Exception failure) {
                recoveryFailures.increment();
            }

            @Override
            public void recoveryFailed(ConsumerRecords<?, ?> records, Exception original, Exception failure) {
                recoveryFailures.increment(records.count());
            }
        };
    }
}
