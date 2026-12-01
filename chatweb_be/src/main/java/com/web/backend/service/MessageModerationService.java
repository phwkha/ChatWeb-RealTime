package com.web.backend.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.exception.custom.InvalidDataException;
import com.web.backend.exception.custom.SystemOverloadException;
import com.web.backend.model.postgres.ChatModerationSetting;
import com.web.backend.repository.ChatModerationSettingRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Optional;

@Service
@Slf4j(topic = "MESSAGE-MODERATION")
public class MessageModerationService {

    private static final int SETTING_ID = 1;
    private static final String TEXT_MODERATION_PATH = "/api/v1/moderation/text";
    private static final String INTERNAL_API_KEY_HEADER = "X-Internal-Api-Key";
    private static final String AI_UNAVAILABLE_LABEL = "AI_UNAVAILABLE";
    private static final String ERROR_NOT_CONFIGURED_KEY = "error.moderation.not_configured";
    private static final String ERROR_UNAVAILABLE_KEY = "error.moderation.unavailable";
    private static final String ERROR_REJECTED_KEY = "error.moderation.rejected";

    private final ChatModerationSettingRepository settings;
    private final RestClient moderationRestClient;
    private final String internalApiKey;

    public MessageModerationService(ChatModerationSettingRepository settings,
            @Qualifier("moderationRestClient") RestClient moderationRestClient,
            @Value("${app.moderation.internal-api-key}") String internalApiKey) {
        this.settings = settings;
        this.moderationRestClient = moderationRestClient;
        this.internalApiKey = internalApiKey;
    }

    public boolean isEnabled() {
        return settings.findById(SETTING_ID).map(ChatModerationSetting::isEnabled).orElse(false);
    }

    public void setEnabled(boolean enabled) {
        if (enabled && !StringUtils.hasText(internalApiKey)) {
            throw new InvalidDataException(Translator.tolocale(ERROR_NOT_CONFIGURED_KEY));
        }
        settings.upsert(SETTING_ID, enabled);
    }

    public Optional<String> moderateText(String content, Object request) {
        if (!StringUtils.hasText(content)) {
            return Optional.empty();
        }

        ModerationResponse response;
        try {
            if (!isEnabled()) {
                return Optional.empty();
            }
            if (!StringUtils.hasText(internalApiKey)) {
                throw unavailable(request);
            }
            response = moderationRestClient.post()
                    .uri(TEXT_MODERATION_PATH)
                    .header(INTERNAL_API_KEY_HEADER, internalApiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new ModerationRequest(content))
                    .retrieve()
                    .body(ModerationResponse.class);
        } catch (RestClientException | DataAccessException failure) {
            log.warn("Unable to check message content ({})", failure.getClass().getSimpleName());
            throw unavailable(request);
        }

        if (response == null || response.code() != HttpStatus.OK.value()
                || response.data() == null || response.data().action() == null
                || response.data().action().label() == null) {
            throw unavailable(request);
        }

        ModerationDecision decision = response.data();
        return switch (decision.action().label()) {
            case ALLOW -> Optional.of(content);
            case WARNING -> {
                if (!StringUtils.hasText(decision.replacementText())) {
                    throw unavailable(request);
                }
                yield Optional.of(decision.replacementText());
            }
            case REVIEW -> {
                if (decision.reason() != null && AI_UNAVAILABLE_LABEL.equals(decision.reason().label())) {
                    throw unavailable(request);
                }
                throw rejected(request);
            }
            case HIDE, BLOCK -> throw rejected(request);
        };
    }

    private SystemOverloadException unavailable(Object request) {
        return new SystemOverloadException(Translator.tolocale(ERROR_UNAVAILABLE_KEY), request);
    }

    private InvalidDataException rejected(Object request) {
        return new InvalidDataException(Translator.tolocale(ERROR_REJECTED_KEY), request);
    }

    private enum ModerationAction { ALLOW, WARNING, HIDE, BLOCK, REVIEW }

    private record ModerationRequest(String content) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ModerationResponse(int code, ModerationDecision data) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ModerationDecision(Action action, Reason reason, String replacementText) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Action(ModerationAction label) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Reason(String label) { }
}
