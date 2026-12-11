package com.web.backend.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

class RedisOAuth2AuthorizationRequestRepositoryTest {

    private static final String STATE = "oauth-state-123";
    private static final String REDIS_KEY_PREFIX = "oauth2:authorization-request:";

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOperations;
    private ObjectMapper objectMapper;
    private RedisOAuth2AuthorizationRequestRepository repository;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOperations = mock(ValueOperations.class);
        objectMapper = new ObjectMapper();
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        repository = new RedisOAuth2AuthorizationRequestRepository(redisTemplate, objectMapper);
        ReflectionTestUtils.setField(repository, "authorizationRequestTtl", Duration.ofMinutes(5));
    }

    @Test
    void saveLoadAndRemoveAuthorizationRequestUsesHashedStateAndExpires() {
        OAuth2AuthorizationRequest original = authorizationRequest();
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        repository.saveAuthorizationRequest(original, request, response);

        org.mockito.ArgumentCaptor<String> keyCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<String> valueCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(keyCaptor.capture(), valueCaptor.capture(), eq(Duration.ofMinutes(5)));
        String redisKey = keyCaptor.getValue();
        String serializedRequest = valueCaptor.getValue();
        org.junit.jupiter.api.Assertions.assertTrue(redisKey.startsWith(REDIS_KEY_PREFIX));
        org.junit.jupiter.api.Assertions.assertFalse(redisKey.contains(STATE));

        when(valueOperations.get(redisKey)).thenReturn(serializedRequest);
        MockHttpServletRequest callbackRequest = requestWithState();
        OAuth2AuthorizationRequest loaded = repository.loadAuthorizationRequest(callbackRequest);

        assertAuthorizationRequestEquals(original, loaded);

        when(valueOperations.getAndDelete(redisKey)).thenReturn(serializedRequest);
        OAuth2AuthorizationRequest removed = repository.removeAuthorizationRequest(callbackRequest, response);

        assertAuthorizationRequestEquals(original, removed);
        verify(valueOperations).getAndDelete(redisKey);
    }

    @Test
    void loadAndRemoveReturnNullWhenStateIsMissing() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        assertNull(repository.loadAuthorizationRequest(request));
        assertNull(repository.removeAuthorizationRequest(request, new MockHttpServletResponse()));

        verify(redisTemplate, never()).opsForValue();
    }

    @Test
    void loadAndRemoveReturnNullWhenRedisEntryIsMissing() {
        when(valueOperations.get(any(String.class))).thenReturn(null);
        when(valueOperations.getAndDelete(any(String.class))).thenReturn(null);

        assertNull(repository.loadAuthorizationRequest(requestWithState()));
        assertNull(repository.removeAuthorizationRequest(requestWithState(), new MockHttpServletResponse()));
    }

    @Test
    void saveNullAuthorizationRequestDeletesStateEntryWhenPresent() {
        repository.saveAuthorizationRequest(null, requestWithState(), new MockHttpServletResponse());

        verify(redisTemplate).delete(org.mockito.ArgumentMatchers.startsWith(REDIS_KEY_PREFIX));
    }

    @Test
    void saveNullAuthorizationRequestDoesNothingWithoutState() {
        repository.saveAuthorizationRequest(null, new MockHttpServletRequest(), new MockHttpServletResponse());

        verify(redisTemplate, never()).delete(any(String.class));
    }

    @Test
    void loadAndRemoveReturnNullWhenStoredJsonIsInvalid() {
        when(valueOperations.get(any(String.class))).thenReturn("not-json");
        when(valueOperations.getAndDelete(any(String.class))).thenReturn("not-json");

        assertNull(repository.loadAuthorizationRequest(requestWithState()));
        assertNull(repository.removeAuthorizationRequest(requestWithState(), new MockHttpServletResponse()));
    }

    @Test
    void saveThrowsWhenAuthorizationRequestCannotBeSerialized() throws JsonProcessingException {
        ObjectMapper failingObjectMapper = mock(ObjectMapper.class);
        when(failingObjectMapper.writeValueAsString(any()))
                .thenThrow(new JsonProcessingException("serialization failed") {
                });
        RedisOAuth2AuthorizationRequestRepository failingRepository = new RedisOAuth2AuthorizationRequestRepository(
                redisTemplate, failingObjectMapper);
        ReflectionTestUtils.setField(failingRepository, "authorizationRequestTtl", Duration.ofMinutes(5));

        assertThrows(IllegalStateException.class,
                () -> failingRepository.saveAuthorizationRequest(
                        authorizationRequest(), new MockHttpServletRequest(), new MockHttpServletResponse()));
    }

    private OAuth2AuthorizationRequest authorizationRequest() {
        return OAuth2AuthorizationRequest.authorizationCode()
                .authorizationUri("https://accounts.google.com/o/oauth2/v2/auth")
                .clientId("google-client-id")
                .redirectUri("https://chat.example.com/login/oauth2/code/google")
                .scopes(Set.of("openid", "email", "profile"))
                .state(STATE)
                .additionalParameters(Map.of("prompt", "consent"))
                .attributes(Map.of("registration_id", "google"))
                .build();
    }

    private MockHttpServletRequest requestWithState() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setParameter("state", STATE);
        return request;
    }

    private void assertAuthorizationRequestEquals(
            OAuth2AuthorizationRequest expected, OAuth2AuthorizationRequest actual) {
        assertEquals(expected.getAuthorizationUri(), actual.getAuthorizationUri());
        assertEquals(expected.getClientId(), actual.getClientId());
        assertEquals(expected.getRedirectUri(), actual.getRedirectUri());
        assertEquals(expected.getScopes(), actual.getScopes());
        assertEquals(expected.getState(), actual.getState());
        assertEquals(expected.getAdditionalParameters(), actual.getAdditionalParameters());
        assertEquals(expected.getAttributes(), actual.getAttributes());
    }
}
