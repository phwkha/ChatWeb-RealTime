package com.web.backend.controller;

import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.request.UpdateChatModerationRequest;
import com.web.backend.controller.response.ApiResponse;
import com.web.backend.controller.response.ChatModerationSettingsResponse;
import com.web.backend.service.MessageModerationService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/chat-moderation")
@PreAuthorize("hasAuthority('ADMIN_MANAGE_CHAT_MODERATION')")
@RequiredArgsConstructor
public class AdminChatModerationController {

    private static final String SUCCESS_OPERATION_KEY = "success.sys.operation";
    private static final String SUCCESS_UPDATED_KEY = "success.moderation.updated";

    private final MessageModerationService moderationService;

    @GetMapping
    public ResponseEntity<ApiResponse<ChatModerationSettingsResponse>> getSettings() {
        return settingsResponse(moderationService.isEnabled(), SUCCESS_OPERATION_KEY);
    }

    @PutMapping
    public ResponseEntity<ApiResponse<ChatModerationSettingsResponse>> updateSettings(
            @Valid @RequestBody UpdateChatModerationRequest request) {
        moderationService.setEnabled(request.enabled());
        return settingsResponse(request.enabled(), SUCCESS_UPDATED_KEY);
    }

    private ResponseEntity<ApiResponse<ChatModerationSettingsResponse>> settingsResponse(boolean enabled, String key) {
        return ResponseEntity.ok(ApiResponse.success(HttpStatus.OK.value(), Translator.tolocale(key),
                new ChatModerationSettingsResponse(enabled)));
    }
}
