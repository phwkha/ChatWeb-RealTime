package com.web.backend;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import com.web.backend.kafka.avro.ChatMessageAvro;

@SpringBootTest(properties = "spring.task.scheduling.thread-name-prefix=AppScheduled-")
@ActiveProfiles("test")
class BackendApplicationTests {

    @Autowired
    @Qualifier("taskScheduler")
    private ThreadPoolTaskScheduler taskScheduler;

    @Autowired
    @Qualifier("consumerDeduplicationTaskScheduler")
    private ThreadPoolTaskScheduler consumerDeduplicationTaskScheduler;

    @MockitoBean
    private KafkaListenerEndpointRegistry kafkaListenerEndpointRegistry;

    @MockitoBean
    private org.springframework.kafka.core.KafkaAdmin kafkaAdmin;

    @MockitoBean
    private KafkaTemplate<String, Object> kafkaTemplate;

    @MockitoBean
    private KafkaTemplate<String, ChatMessageAvro> avroChatKafkaTemplate;

    @Test
    void contextLoads() {
        assertThat(taskScheduler).isNotSameAs(consumerDeduplicationTaskScheduler);
        assertThat(taskScheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(4);
        assertThat(taskScheduler.getThreadNamePrefix()).isEqualTo("AppScheduled-");
        assertThat(consumerDeduplicationTaskScheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(2);
        assertThat(consumerDeduplicationTaskScheduler.getThreadNamePrefix()).isEqualTo("ConsumerDedup-");
        assertThat(consumerDeduplicationTaskScheduler.getScheduledThreadPoolExecutor().getRemoveOnCancelPolicy())
                .isTrue();
    }

}
