package com.web.backend.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.request.MarkReadRequest;
import com.web.backend.controller.response.ChatMessageResponse;
import com.web.backend.controller.response.CursorResponse;
import com.web.backend.controller.response.MessageSystemResponse;
import com.web.backend.controller.response.UnreadCountsResponse;
import com.web.backend.jwt.JwtAuthenticationFilter;
import com.web.backend.model.postgres.UserEntity;
import com.web.backend.service.JwtService;
import com.web.backend.service.MessageService;
import com.web.backend.service.UserServiceDetail;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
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
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@WebMvcTest(controllers = MessageController.class, excludeAutoConfiguration = {
                SecurityAutoConfiguration.class,
                SecurityFilterAutoConfiguration.class,
                OAuth2ClientAutoConfiguration.class,
                OAuth2ClientWebSecurityAutoConfiguration.class,
                OAuth2ResourceServerAutoConfiguration.class
}, excludeFilters = {
                @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = JwtAuthenticationFilter.class)
})
class MessageControllerTest {

        @Autowired
        private MockMvc mockMvc;

        @Autowired
        private ObjectMapper objectMapper;

        @MockitoBean
        private MessageService messageService;

        @MockitoBean
        private SimpMessagingTemplate simpMessagingTemplate;

        @MockitoBean
        private JwtService jwtService;

        @MockitoBean
        private UserServiceDetail userServiceDetail;

        @MockitoBean
        private com.web.backend.service.WebSocketRoutingService webSocketRoutingService;

        @MockitoBean
        private RedisTemplate<String, Object> redisTemplate;

        private UsernamePasswordAuthenticationToken mockAuth;
        private UserEntity mockUser;

        @BeforeEach
        void setUp() {
                ResourceBundleMessageSource messageSource = new ResourceBundleMessageSource();
                messageSource.setBasename("i18n/messages");
                messageSource.setDefaultEncoding("UTF-8");
                Translator.setStaticMessageSource(messageSource);

                mockUser = new UserEntity();
                mockUser.setUsername("testuser");

                mockAuth = new UsernamePasswordAuthenticationToken(mockUser, null, Collections.emptyList());
        }

        @Test
        void testGetPrivateMessage_Success() throws Exception {
                ChatMessageResponse chatResponse = ChatMessageResponse.builder()
                                .id("msg123")
                                .content("Hello!")
                                .build();

                CursorResponse<ChatMessageResponse> cursorResponse = new CursorResponse<>(List.of(chatResponse),
                                "nextCursor123", true);

                when(messageService.findPrivateMessageWithCursor("testuser", "otheruser", "cursor123",
                                20))
                                .thenReturn(cursorResponse);

                mockMvc.perform(get("/api/messages/private")
                                .principal(mockAuth)
                                .param("user1", "testuser")
                                .param("user2", "otheruser")
                                .param("cursor", "cursor123")
                                .param("size", "20"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.code").value(200))
                                .andExpect(jsonPath("$.data.content[0].id").value("msg123"))
                                .andExpect(jsonPath("$.data.nextCursor").value("nextCursor123"));
        }

        @Test
        void testGetUnreadCounts_Success() throws Exception {
                Map<String, Long> counts = new HashMap<>();
                counts.put("otheruser", 5L);

                UnreadCountsResponse unreadResponse = UnreadCountsResponse.builder()
                                .unreadCounts(counts)
                                .build();

                when(messageService.getUnreadMessageCounts("testuser")).thenReturn(unreadResponse);

                mockMvc.perform(get("/api/messages/unread-counts")
                                .principal(mockAuth))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.code").value(200))
                                .andExpect(jsonPath("$.data.unreadCounts.otheruser").value(5));
        }

        @Test
        void testMarkAsRead_Success() throws Exception {
                MarkReadRequest request = new MarkReadRequest();
                request.setSender("otheruser");

                mockMvc.perform(post("/api/messages/mark-as-read")
                                .principal(mockAuth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(request)))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.code").value(200));

                verify(messageService).markMessagesAsRead(eq("testuser"), any(MarkReadRequest.class));
        }

        @Test
        void testGetMessageById_Success() throws Exception {
                ChatMessageResponse chatResponse = ChatMessageResponse.builder()
                                .id("msg123")
                                .content("Hello!")
                                .build();

                when(messageService.getMessageById("msg123", "testuser")).thenReturn(chatResponse);

                mockMvc.perform(get("/api/messages/msg123")
                                .principal(mockAuth))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.code").value(200))
                                .andExpect(jsonPath("$.data.id").value("msg123"));
        }

        @Test
        void testSearchMessages_Success() throws Exception {
                ChatMessageResponse chatResponse = ChatMessageResponse.builder()
                                .id("msg123")
                                .content("Hello search!")
                                .build();

                CursorResponse<ChatMessageResponse> cursorResponse = new CursorResponse<>(List.of(chatResponse),
                                "nextCursor123", true);

                when(messageService.searchMessages("testuser", "otheruser", "Hello", "cursor123",
                                20))
                                .thenReturn(cursorResponse);

                mockMvc.perform(get("/api/messages/search")
                                .principal(mockAuth)
                                .param("user2", "otheruser")
                                .param("keyword", "Hello")
                                .param("cursor", "cursor123")
                                .param("size", "20"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.code").value(200))
                                .andExpect(jsonPath("$.data.content[0].id").value("msg123"))
                                .andExpect(jsonPath("$.data.content[0].content").value("Hello search!"))
                                .andExpect(jsonPath("$.data.nextCursor").value("nextCursor123"));
        }

        @Test
        void testGetSystemMessages_Success() throws Exception {
                MessageSystemResponse msg = MessageSystemResponse.builder()
                                .sender("system")
                                .content("System update")
                                .build();
                CursorResponse<MessageSystemResponse> cursorResponse = new CursorResponse<>(List.of(msg),
                                "nextCursor123", true);

                when(messageService.findSystemMessageWithCursor("cursor123", 20))
                                .thenReturn(cursorResponse);

                mockMvc.perform(get("/api/messages/system")
                                .param("cursor", "cursor123")
                                .param("size", "20"))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.code").value(200))
                                .andExpect(jsonPath("$.data.content[0].sender").value("system"));
        }
        @ParameterizedTest
        @ValueSource(strings = {"edit", "revoke", "reaction"})
        void formerHttpMutationRoutesNoLongerInvokeTheService(String action) throws Exception {
                var request = action.equals("edit") ? put("/api/messages/edit")
                                : action.equals("revoke") ? delete("/api/messages/revoke")
                                : post("/api/messages/reaction");
                var result = mockMvc.perform(request.principal(mockAuth).contentType(MediaType.APPLICATION_JSON)
                                .content("{\"messageId\":\"message\",\"recipient\":\"otheruser\",\"newContent\":\"edited\"}"))
                                .andReturn();
                assertThat(result.getHandler()).isNull();
                verifyNoInteractions(messageService);
        }

}
