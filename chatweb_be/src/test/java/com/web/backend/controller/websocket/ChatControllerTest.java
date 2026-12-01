package com.web.backend.controller.websocket;

import com.web.backend.controller.request.ChatMessageRequest;
import com.web.backend.controller.request.EditMessageRequest;
import com.web.backend.controller.request.RevokeMessageRequest;
import com.web.backend.controller.request.ReactionRequest;
import com.web.backend.controller.request.MessageSystemRequest;
import com.web.backend.controller.request.WorldChatRequest;
import com.web.backend.exception.WebSocketErrorHandler;
import com.web.backend.model.postgres.UserEntity;
import com.web.backend.service.ChatService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.lang.reflect.Method;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class ChatControllerTest {

    @Mock
    private ChatService chatService;

    @Mock
    private WebSocketErrorHandler webSocketErrorHandler;


    @InjectMocks
    private ChatController chatController;

    private UsernamePasswordAuthenticationToken mockAuth;
    private UserEntity mockUser;

    @BeforeEach
    void setUp() {
        mockUser = new UserEntity();
        mockUser.setUsername("testuser");
        mockAuth = new UsernamePasswordAuthenticationToken(mockUser, null, Collections.emptyList());
    }

    @Test
    void testSendMessageSystem_Success() {
        MessageSystemRequest request = new MessageSystemRequest();
        request.setContent("system message");

        chatController.sendMessage(request, mockAuth);

        verify(chatService).sendSystemMessage("testuser", request);
    }

    @Test
    void testSendPrivateMessage_Success() {
        ChatMessageRequest request = new ChatMessageRequest();
        request.setRecipient("otheruser");
        request.setContent("hello");

        chatController.sendPrivateMessage(request, mockAuth);

        verify(chatService).sendPrivateMessage("testuser", request);
    }

    @Test
    void testSendWorldChat_Success() {
        WorldChatRequest request = new WorldChatRequest("Hello World Chat!");

        chatController.sendWorldChat(request, mockAuth);

        verify(chatService).sendWorldChatMessage(mockUser, request);
    }

    @Test
    void testSendWorldChat_SecurityAndMappingAnnotations() throws NoSuchMethodException {
        Method method = ChatController.class.getMethod("sendWorldChat", WorldChatRequest.class, org.springframework.security.core.Authentication.class);

        MessageMapping messageMapping = method.getAnnotation(MessageMapping.class);
        assertThat(messageMapping).isNotNull();
        assertThat(messageMapping.value()).containsExactly("/chat/sendWorldChat");

        PreAuthorize preAuthorize = method.getAnnotation(PreAuthorize.class);
        assertThat(preAuthorize).isNotNull();
        assertThat(preAuthorize.value()).isEqualTo("hasAnyAuthority('USER_SEND_WORLD_CHAT', 'ADMIN_SEND-MESSAGE')");
    }

    @Test
    void testSendMessageSystem_SecurityAndMappingAnnotations() throws NoSuchMethodException {
        Method method = ChatController.class.getMethod("sendMessage", MessageSystemRequest.class, org.springframework.security.core.Authentication.class);

        MessageMapping messageMapping = method.getAnnotation(MessageMapping.class);
        assertThat(messageMapping).isNotNull();
        assertThat(messageMapping.value()).containsExactly("/chat/sendMessageSystem");

        PreAuthorize preAuthorize = method.getAnnotation(PreAuthorize.class);
        assertThat(preAuthorize).isNotNull();
        assertThat(preAuthorize.value()).isEqualTo("hasAuthority('ADMIN_SEND-MESSAGE')");
    }

    @Test
    void testSendPrivateMessage_MappingAnnotation() throws NoSuchMethodException {
        Method method = ChatController.class.getMethod("sendPrivateMessage", ChatMessageRequest.class, org.springframework.security.core.Authentication.class);

        MessageMapping messageMapping = method.getAnnotation(MessageMapping.class);
        assertThat(messageMapping).isNotNull();
        assertThat(messageMapping.value()).containsExactly("/chat/sendPrivateMessage");
    }
    @Test
    void messageMutationsEachForwardTheirOwnRequestDtoToTheService() {
        EditMessageRequest edit = new EditMessageRequest();
        RevokeMessageRequest revoke = new RevokeMessageRequest();
        ReactionRequest reaction = new ReactionRequest();
        chatController.editMessage(edit, mockAuth);
        chatController.revokeMessage(revoke, mockAuth);
        chatController.reactToMessage(reaction, mockAuth);
        verify(chatService).editMessage("testuser", edit);
        verify(chatService).revokeMessage("testuser", revoke);
        verify(chatService).reactToMessage("testuser", reaction);
    }

    @Test
    void springBindsEachMutationDestinationToItsOwnRequestType() {
        ChatService chat = org.mockito.Mockito.mock(ChatService.class);
        var validator = new org.springframework.validation.beanvalidation.LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        try (var context = new org.springframework.context.support.StaticApplicationContext()) {
            context.getBeanFactory().registerSingleton("chat", new ChatController(chat));
            context.refresh();
            var inbound = new org.springframework.messaging.support.ExecutorSubscribableChannel();
            var outbound = new org.springframework.messaging.support.ExecutorSubscribableChannel();
            var handler = new org.springframework.messaging.simp.annotation.support.SimpAnnotationMethodMessageHandler(
                    inbound, outbound, new org.springframework.messaging.simp.SimpMessagingTemplate(outbound));
            handler.setApplicationContext(context);
            handler.setDestinationPrefixes(java.util.List.of("/app"));
            handler.setMessageConverter(new org.springframework.messaging.converter.MappingJackson2MessageConverter());
            handler.setValidator(validator);
            handler.afterPropertiesSet();
            java.util.Map<String, String> commands = java.util.Map.of(
                    "editMessage", "{\"messageId\":\"message\",\"recipient\":\"bob\",\"newContent\":\"edited\"}",
                    "revokeMessage", "{\"messageId\":\"message\",\"recipient\":\"bob\"}",
                    "reactToMessage", "{\"messageId\":\"message\",\"recipient\":\"bob\",\"reactionType\":\"HEART\"}");
            commands.forEach((path, json) -> {
                var headers = org.springframework.messaging.simp.SimpMessageHeaderAccessor.create(
                        org.springframework.messaging.simp.SimpMessageType.MESSAGE);
                headers.setDestination("/app/chat/" + path);
                headers.setSessionId("session");
                headers.setSessionAttributes(new java.util.HashMap<>());
                headers.setUser(mockAuth);
                headers.setContentType(org.springframework.util.MimeTypeUtils.APPLICATION_JSON);
                handler.handleMessage(org.springframework.messaging.support.MessageBuilder.createMessage(
                        json.getBytes(java.nio.charset.StandardCharsets.UTF_8), headers.getMessageHeaders()));
            });
            verify(chat).editMessage(org.mockito.ArgumentMatchers.eq("testuser"),
                    org.mockito.ArgumentMatchers.argThat(request -> "edited".equals(request.getNewContent())));
            verify(chat).revokeMessage(org.mockito.ArgumentMatchers.eq("testuser"),
                    org.mockito.ArgumentMatchers.argThat(request -> "message".equals(request.getMessageId())));
            verify(chat).reactToMessage(org.mockito.ArgumentMatchers.eq("testuser"),
                    org.mockito.ArgumentMatchers.argThat(request -> request.getReactionType() == com.web.backend.common.ReactionType.HEART));
        } finally {
            validator.close();
        }
    }

    @Test
    void springRoutesSynchronousMutationErrorsThroughTheSharedAdvice() throws Exception {
        ChatService chat = org.mockito.Mockito.mock(ChatService.class);
        var routing = org.mockito.Mockito.mock(com.web.backend.service.WebSocketRoutingService.class);
        var requests = new java.util.ArrayList<Object>();
        org.mockito.stubbing.Answer<Void> fail = invocation -> {
            Object request = invocation.getArgument(1);
            requests.add(request);
            if (request instanceof EditMessageRequest edit) {
                if ("missing".equals(edit.getNewContent())) {
                    throw new com.web.backend.exception.custom.ResourceNotFoundException("Missing", request);
                }
                throw new com.web.backend.exception.custom.AccessForbiddenException("Forbidden", request);
            }
            if (request instanceof RevokeMessageRequest) {
                throw new com.web.backend.exception.custom.SystemOverloadException("Kafka unavailable", request);
            }
            throw new com.web.backend.exception.custom.TooManyRequestsException("error.auth.too_many_attempts", 60);
        };
        org.mockito.Mockito.doAnswer(fail).when(chat).editMessage(
                org.mockito.ArgumentMatchers.eq("testuser"), org.mockito.ArgumentMatchers.any(EditMessageRequest.class));
        org.mockito.Mockito.doAnswer(fail).when(chat).revokeMessage(
                org.mockito.ArgumentMatchers.eq("testuser"), org.mockito.ArgumentMatchers.any(RevokeMessageRequest.class));
        org.mockito.Mockito.doAnswer(fail).when(chat).reactToMessage(
                org.mockito.ArgumentMatchers.eq("testuser"), org.mockito.ArgumentMatchers.any(ReactionRequest.class));
        var messages = new org.springframework.context.support.ResourceBundleMessageSource();
        messages.setBasename("i18n/messages");
        messages.setDefaultEncoding("UTF-8");
        com.web.backend.config.localresolverconfig.Translator.setStaticMessageSource(messages);
        var validator = new org.springframework.validation.beanvalidation.LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        try (var context = new org.springframework.context.support.StaticApplicationContext()) {
            context.getBeanFactory().registerSingleton("chat", new ChatController(chat));
            context.getBeanFactory().registerSingleton("errors", new WebSocketErrorHandler(routing));
            context.refresh();
            var inbound = new org.springframework.messaging.support.ExecutorSubscribableChannel();
            var outbound = new org.springframework.messaging.support.ExecutorSubscribableChannel();
            var handler = new org.springframework.web.socket.messaging.WebSocketAnnotationMethodMessageHandler(
                    inbound, outbound, new org.springframework.messaging.simp.SimpMessagingTemplate(outbound));
            handler.setApplicationContext(context);
            handler.setDestinationPrefixes(java.util.List.of("/app"));
            handler.setMessageConverter(new org.springframework.messaging.converter.MappingJackson2MessageConverter());
            handler.setValidator(validator);
            handler.afterPropertiesSet();
            var commands = java.util.List.of(
                    java.util.Map.entry("editMessage", "{\"messageId\":\"message\",\"recipient\":\"bob\",\"newContent\":\"edited\"}"),
                    java.util.Map.entry("revokeMessage", "{\"messageId\":\"message\",\"recipient\":\"bob\"}"),
                    java.util.Map.entry("reactToMessage", "{\"messageId\":\"message\",\"recipient\":\"bob\",\"reactionType\":\"HEART\"}"),
                    java.util.Map.entry("editMessage", "{\"messageId\":\"message\",\"recipient\":\"bob\",\"newContent\":\"missing\"}"));
            commands.forEach(command -> {
                var headers = org.springframework.messaging.simp.SimpMessageHeaderAccessor.create(
                        org.springframework.messaging.simp.SimpMessageType.MESSAGE);
                headers.setDestination("/app/chat/" + command.getKey());
                headers.setSessionId("session");
                headers.setSessionAttributes(new java.util.HashMap<>());
                headers.setUser(mockAuth);
                headers.setContentType(org.springframework.util.MimeTypeUtils.APPLICATION_JSON);
                handler.handleMessage(org.springframework.messaging.support.MessageBuilder.createMessage(
                        command.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8), headers.getMessageHeaders()));
            });
            var errors = org.mockito.ArgumentCaptor.forClass(Object.class);
            verify(routing, org.mockito.Mockito.times(4)).routeMessage(org.mockito.ArgumentMatchers.eq("testuser"),
                    org.mockito.ArgumentMatchers.eq("/queue/errors"), errors.capture());
            var expectedCodes = java.util.List.of(com.web.backend.common.ErrorCode.ACCESS_FORBIDDEN,
                    com.web.backend.common.ErrorCode.SYSTEM_OVERLOAD, com.web.backend.common.ErrorCode.RATE_LIMITED,
                    com.web.backend.common.ErrorCode.RESOURCE_NOT_FOUND);
            for (int i = 0; i < expectedCodes.size(); i++) {
                var error = (com.web.backend.controller.response.ErrorSocketResponse) errors.getAllValues().get(i);
                assertThat(error.getErrorCode()).isEqualTo(expectedCodes.get(i));
                assertThat(error.getCode()).isEqualTo(expectedCodes.get(i).getHttpStatus());
                if (expectedCodes.get(i) == com.web.backend.common.ErrorCode.RATE_LIMITED) {
                    assertThat(error.getRequest()).isNull();
                } else {
                    assertThat(error.getRequest()).isSameAs(requests.get(i));
                }
            }
        } finally {
            validator.close();
        }
    }

}
