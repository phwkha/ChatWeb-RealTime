package com.web.backend.model.postgres;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;

@Entity
@Table(name = "chat_moderation_setting")
@Getter
public class ChatModerationSetting {
    @Id
    private Integer id;

    @Column(nullable = false)
    private boolean enabled;
}
