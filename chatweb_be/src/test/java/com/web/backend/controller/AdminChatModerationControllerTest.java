package com.web.backend.controller;

import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.jwt.JwtAuthenticationFilter;
import com.web.backend.service.MessageModerationService;
import com.web.backend.service.WebSocketRoutingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.security.oauth2.client.OAuth2ClientAutoConfiguration;
import org.springframework.boot.autoconfigure.security.oauth2.client.servlet.OAuth2ClientWebSecurityAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@WebMvcTest(controllers = AdminChatModerationController.class, excludeAutoConfiguration = {
        OAuth2ClientAutoConfiguration.class, OAuth2ClientWebSecurityAutoConfiguration.class
}, excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = JwtAuthenticationFilter.class))
@Import(AdminChatModerationControllerTest.MethodSecurity.class)
class AdminChatModerationControllerTest {

    private static final String SETTINGS_PATH = "/api/admin/chat-moderation";
    private static final String MANAGE_PERMISSION = "ADMIN_MANAGE_CHAT_MODERATION";

    @TestConfiguration(proxyBeanMethods = false)
    @EnableMethodSecurity
    static class MethodSecurity { }

    @Autowired private MockMvc mvc;
    @MockitoBean private MessageModerationService moderationService;
    @MockitoBean private WebSocketRoutingService webSocketRoutingService;

    @BeforeEach
    void setUp() {
        ResourceBundleMessageSource messages = new ResourceBundleMessageSource();
        messages.setBasename("i18n/messages");
        messages.setDefaultEncoding("UTF-8");
        Translator.setStaticMessageSource(messages);
    }

    @Test
    @WithMockUser(authorities = MANAGE_PERMISSION)
    void readsTheSetting() throws Exception {
        when(moderationService.isEnabled()).thenReturn(true);
        mvc.perform(get(SETTINGS_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true));
    }

    @Test
    @WithMockUser(authorities = MANAGE_PERMISSION)
    void savesAnExplicitDisabledValue() throws Exception {
        mvc.perform(put(SETTINGS_PATH).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false));
        verify(moderationService).setEnabled(false);
    }

    @Test
    @WithMockUser(authorities = MANAGE_PERMISSION)
    void requiresAValueWhenUpdating() throws Exception {
        mvc.perform(put(SETTINGS_PATH).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(moderationService);
    }

    @Test
    @WithMockUser(authorities = "ADMIN_VIEW_REPORTS")
    void deniesReadAndWriteWithoutTheModerationPermission() throws Exception {
        mvc.perform(get(SETTINGS_PATH)).andExpect(status().isForbidden());
        mvc.perform(put(SETTINGS_PATH).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(moderationService);
    }
}
