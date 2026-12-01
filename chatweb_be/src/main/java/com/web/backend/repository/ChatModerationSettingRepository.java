package com.web.backend.repository;

import com.web.backend.model.postgres.ChatModerationSetting;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ChatModerationSettingRepository extends JpaRepository<ChatModerationSetting, Integer> {

    @Modifying
    @Transactional
    @Query(value = """
            INSERT INTO chat_moderation_setting (id, enabled) VALUES (:id, :enabled)
            ON CONFLICT (id) DO UPDATE SET enabled = EXCLUDED.enabled
            """, nativeQuery = true)
    void upsert(@Param("id") int id, @Param("enabled") boolean enabled);
}
