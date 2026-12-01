package com.web.backend.service;

import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.exception.custom.InvalidDataException;
import com.web.backend.exception.custom.SystemOverloadException;
import com.web.backend.model.postgres.ChatModerationSetting;
import com.web.backend.repository.ChatModerationSettingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestClient;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class MessageModerationServiceTest {

    private static final String BASE_URL = "http://moderation:8090";
    private static final String CONTENT = "Văn bản gốc";
    private static final String KEY = "test-internal-key";
    private final ChatModerationSettingRepository settings = mock(ChatModerationSettingRepository.class);
    private final Object request = new Object();
    private RestClient client;
    private MockRestServiceServer server;
    private MessageModerationService service;

    @BeforeEach
    void setUp() {
        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("i18n/messages");
        messages.setDefaultEncoding("UTF-8");
        Translator.setStaticMessageSource(messages);

        var builder = RestClient.builder().baseUrl(BASE_URL);
        server = MockRestServiceServer.bindTo(builder).build();
        client = builder.build();
        service = new MessageModerationService(settings, client, KEY);
    }

    @Test
    void skipsTheRemoteCallWhenTheSettingIsAbsentOrDisabled() {
        assertThat(service.isEnabled()).isFalse();
        assertThat(service.moderateText(CONTENT, request)).isEmpty();
        when(settings.findById(1)).thenReturn(Optional.of(mock(ChatModerationSetting.class)));
        assertThat(service.moderateText(CONTENT, request)).isEmpty();
        server.verify();
    }

    @Test
    void skipsBlankContentBeforeReadingSettings() {
        assertThat(service.moderateText(null, request)).isEmpty();
        assertThat(service.moderateText(" \n", request)).isEmpty();
        verifyNoInteractions(settings);
    }

    @Test
    void storesBothEnabledAndDisabledSettings() {
        service.setEnabled(true);
        service.setEnabled(false);
        verify(settings).upsert(1, true);
        verify(settings).upsert(1, false);
    }

    @Test
    void withoutAKeyOnlyDisablingIsAllowed() {
        var unconfigured = new MessageModerationService(settings, client, " ");

        assertThatExceptionOfType(InvalidDataException.class).isThrownBy(() -> unconfigured.setEnabled(true));
        unconfigured.setEnabled(false);
        verify(settings, never()).upsert(1, true);
        verify(settings).upsert(1, false);

        enableModeration();
        assertThatExceptionOfType(SystemOverloadException.class)
                .isThrownBy(() -> unconfigured.moderateText(CONTENT, request));
    }

    @Test
    void sendsTheDocumentedPayloadAndKeepsTheOriginalOnAllow() {
        enableModeration();
        expectCheck(withSuccess(result("ALLOW", "NONE", "\"changed\""), MediaType.APPLICATION_JSON));

        assertThat(service.moderateText(CONTENT, request)).contains(CONTENT);
        server.verify();
    }

    @Test
    void appliesReplacementTextOnWarning() {
        enableModeration();
        expectCheck(withSuccess(result("WARNING", "PROFANITY", "\"V**n bản gốc\""), MediaType.APPLICATION_JSON));

        assertThat(service.moderateText(CONTENT, request)).contains("V**n bản gốc");
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOCK", "HIDE", "REVIEW"})
    void blocksPublicationForRejectedContent(String action) {
        enableModeration();
        expectCheck(withSuccess(result(action, "OTHER", "null"), MediaType.APPLICATION_JSON));

        assertThatExceptionOfType(InvalidDataException.class)
                .isThrownBy(() -> service.moderateText(CONTENT, request))
                .satisfies(error -> assertThat(error.getRequestData()).isSameAs(request));
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "not JSON", "{\"code\":200,\"data\":{\"action\":{\"label\":\"UNKNOWN\"}}}"})
    void failsClosedWhenTheResponseIsUnusable(String body) {
        enableModeration();
        expectCheck(withSuccess(body, MediaType.APPLICATION_JSON));
        assertUnavailable();
        server.verify();
    }

    @Test
    void failsClosedOnAiUnavailableEvenWithHttp200() {
        enableModeration();
        expectCheck(withSuccess(result("REVIEW", "AI_UNAVAILABLE", "null"), MediaType.APPLICATION_JSON));
        assertUnavailable();
        server.verify();
    }

    @Test
    void failsClosedOnHttpErrorOrMissingReplacement() {
        enableModeration();
        expectCheck(withStatus(HttpStatus.UNAUTHORIZED));
        expectCheck(withSuccess(result("WARNING", "PROFANITY", "null"), MediaType.APPLICATION_JSON));
        assertUnavailable();
        assertUnavailable();
        server.verify();
    }

    @Test
    void failsClosedWhenTheSettingCannotBeRead() {
        when(settings.findById(1)).thenThrow(new DataAccessResourceFailureException("Postgres unavailable"));
        assertUnavailable();
        server.verify();
    }

    private void enableModeration() {
        var enabled = mock(ChatModerationSetting.class);
        when(enabled.isEnabled()).thenReturn(true);
        when(settings.findById(1)).thenReturn(Optional.of(enabled));
    }

    private void expectCheck(ResponseCreator response) {
        server.expect(requestTo(BASE_URL + "/api/v1/moderation/text"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Internal-Api-Key", KEY))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(content().json("{\"content\":\"Văn bản gốc\"}"))
                .andRespond(response);
    }

    private String result(String action, String reason, String replacement) {
        return """
                {"code":200,"status":"success","message":"OK","data":{
                  "safe":false,"action":{"label":"%s","description":"Action"},
                  "reason":{"label":"%s","description":"Reason"},"replacementText":%s}}
                """.formatted(action, reason, replacement);
    }

    private void assertUnavailable() {
        assertThatExceptionOfType(SystemOverloadException.class)
                .isThrownBy(() -> service.moderateText(CONTENT, request))
                .satisfies(error -> assertThat(error.getRequestData()).isSameAs(request));
    }
}
