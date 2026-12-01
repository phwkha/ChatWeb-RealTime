package com.web.backend.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.request.EmailRequest;
import com.web.backend.controller.request.BulkEmailRequest;
import com.web.backend.jwt.JwtAuthenticationFilter;
import com.web.backend.service.AdminService;
import com.web.backend.service.JwtService;
import com.web.backend.service.UserServiceDetail;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.security.oauth2.client.OAuth2ClientAutoConfiguration;
import org.springframework.boot.autoconfigure.security.oauth2.client.servlet.OAuth2ClientWebSecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.oauth2.resource.servlet.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityFilterAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.argThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.messaging.simp.SimpMessagingTemplate;

@ActiveProfiles("test")
@WebMvcTest(controllers = AdminEmailController.class, excludeAutoConfiguration = {
        SecurityAutoConfiguration.class,
        SecurityFilterAutoConfiguration.class,
        OAuth2ClientAutoConfiguration.class,
        OAuth2ClientWebSecurityAutoConfiguration.class,
        OAuth2ResourceServerAutoConfiguration.class
}, excludeFilters = {
        @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = JwtAuthenticationFilter.class)
})
class AdminEmailControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private AdminService adminService;

    @MockitoBean
    private JwtService jwtService;

    @MockitoBean
    private UserServiceDetail userServiceDetail;

    @MockitoBean
    private RedisTemplate<String, Object> redisTemplate;

    @MockitoBean
    private SimpMessagingTemplate simpMessagingTemplate;

    @MockitoBean
    private com.web.backend.service.WebSocketRoutingService webSocketRoutingService;

    @BeforeEach
    void setUp() {
        ResourceBundleMessageSource messageSource = new ResourceBundleMessageSource();
        messageSource.setBasename("i18n/messages");
        messageSource.setDefaultEncoding("UTF-8");
        Translator.setStaticMessageSource(messageSource);
    }

    @Test
    @WithMockUser
    void testSendEmail_Success() throws Exception {
        EmailRequest request = new EmailRequest();
        request.setTo("test@gmail.com");
        request.setSubject("Test Subject");
        request.setText("Test Content");

        mockMvc.perform(post("/api/admin/emails/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        verify(adminService).sendEmail(argThat(payload ->
                payload.getTo().equals("test@gmail.com")
                        && payload.getSubject().equals("Test Subject")
                        && payload.getText().equals("Test Content")));
    }

    @ParameterizedTest
    @CsvSource({
            "invalid-address, Subject, Body",
            "user@example.com, , Body",
            "user@example.com, Subject, "
    })
    @WithMockUser
    void invalidEmailRequestsAreRejectedBeforeDispatch(String to, String subject, String text) throws Exception {
        EmailRequest request = new EmailRequest();
        request.setTo(to);
        request.setSubject(subject);
        request.setText(text);

        mockMvc.perform(post("/api/admin/emails/send")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(adminService);
    }

    @Test
    void testPreAuthorizeAnnotation() throws NoSuchMethodException {
        Method method = AdminEmailController.class.getMethod("sendEmail", EmailRequest.class);
        PreAuthorize preAuthorize = method.getAnnotation(PreAuthorize.class);
        assertThat(preAuthorize).isNotNull();
        assertThat(preAuthorize.value()).isEqualTo("hasAuthority('ADMIN_SEND_EMAIL')");
    }

    @Test
    @WithMockUser
    void bulkEndpointDelegatesWithoutARecipientField() throws Exception {
        mockMvc.perform(post("/api/admin/emails/send-all")
                .header("X-Idempotency-Key", "request-1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"subject\":\"Notice\",\"text\":\"Body\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));
        verify(adminService).sendEmailToAll(argThat(request -> request.getSubject().equals("Notice")
                && request.getText().equals("Body")));
    }

    @Test
    @WithMockUser
    void invalidBulkRequestsAreRejectedBeforePublishing() throws Exception {
        for (var body : java.util.List.of(
                java.util.Map.of("subject", " ", "text", "Body"),
                java.util.Map.of("subject", "Notice", "text", " "),
                java.util.Map.of("subject", "a".repeat(256), "text", "Body"),
                java.util.Map.of("subject", "Notice", "text", "a".repeat(50001)))) {
            mockMvc.perform(post("/api/admin/emails/send-all")
                    .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(adminService);
    }

    @Test
    void bulkEndpointUsesTheExistingPermissionAndIdempotencyProtection() throws Exception {
        var method = AdminEmailController.class.getMethod("sendEmailToAll", BulkEmailRequest.class);
        assertThat(method.getAnnotation(PreAuthorize.class).value()).isEqualTo("hasAuthority('ADMIN_SEND_EMAIL')");
        assertThat(method.getAnnotation(com.web.backend.idempotent.Idempotent.class)).isNotNull();
    }
}
