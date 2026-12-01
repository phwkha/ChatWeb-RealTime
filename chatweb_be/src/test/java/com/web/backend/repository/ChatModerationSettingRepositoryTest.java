package com.web.backend.repository;

import com.web.backend.model.postgres.ChatModerationSetting;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class ChatModerationSettingRepositoryTest {

    @Container
    static final GenericContainer<?> POSTGRES = new GenericContainer<>("postgres:16-alpine")
            .withExposedPorts(5432)
            .withEnv("POSTGRES_DB", "chatweb")
            .withEnv("POSTGRES_USER", "chatweb")
            .withEnv("POSTGRES_PASSWORD", "chatweb-test");

    @Autowired private ChatModerationSettingRepository settings;

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",
                () -> "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/chatweb");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> "chatweb");
        registry.add("spring.datasource.password", () -> "chatweb-test");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void insertsThenReplacesTheSettingInPostgres() {
        assertThat(settings.findById(1)).isEmpty();
        settings.upsert(1, true);
        assertThat(settings.findById(1).map(ChatModerationSetting::isEnabled)).contains(true);
        settings.upsert(1, false);
        assertThat(settings.findById(1).map(ChatModerationSetting::isEnabled)).contains(false);
        assertThat(settings.count()).isEqualTo(1);
    }
}
