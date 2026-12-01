package com.web.backend.controller.request;

import jakarta.validation.constraints.NotNull;

public record UpdateChatModerationRequest(@NotNull Boolean enabled) { }
