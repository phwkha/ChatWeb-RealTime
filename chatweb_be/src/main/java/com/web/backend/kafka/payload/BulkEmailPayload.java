package com.web.backend.kafka.payload;

import java.util.UUID;

public record BulkEmailPayload(String broadcastId, String subject, String content,
        long afterUserId, Long upperUserId) {
    public static BulkEmailPayload create(String subject, String content) {
        return new BulkEmailPayload(UUID.randomUUID().toString(), subject, content, 0, null);
    }

    public BulkEmailPayload nextPage(long lastUserId, long upperUserId) {
        return new BulkEmailPayload(broadcastId, subject, content, lastUserId, upperUserId);
    }
}
