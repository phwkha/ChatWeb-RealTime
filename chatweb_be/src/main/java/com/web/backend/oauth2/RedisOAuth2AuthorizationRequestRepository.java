package com.web.backend.oauth2;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.stereotype.Component;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@RequiredArgsConstructor
@Slf4j(topic = "OAUTH2-AUTHORIZATION-REQUEST")
public class RedisOAuth2AuthorizationRequestRepository
        implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {

    private static final String REDIS_KEY_PREFIX = "oauth2:authorization-request:";
    private static final String STATE_PARAMETER = "state";
    private static final String STATE_HASH_ALGORITHM = "SHA-256";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    @Value("${app.oauth2.authorization-request-ttl:5m}")
    private Duration authorizationRequestTtl;

    @Override
    public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request) {
        String state = request.getParameter(STATE_PARAMETER);
        if (state == null || state.isBlank()) {
            return null;
        }

        String serializedRequest = redisTemplate.opsForValue().get(redisKey(state));
        if (serializedRequest == null) {
            return null;
        }

        try {
            StoredAuthorizationRequest stored = objectMapper.readValue(
                    serializedRequest, StoredAuthorizationRequest.class);
            return stored.toAuthorizationRequest();
        } catch (JsonProcessingException exception) {
            log.warn("Could not deserialize OAuth2 authorization request from Redis", exception);
            return null;
        }
    }

    @Override
    public void saveAuthorizationRequest(OAuth2AuthorizationRequest authorizationRequest,
            HttpServletRequest request, HttpServletResponse response) {
        if (authorizationRequest == null) {
            String state = request.getParameter(STATE_PARAMETER);
            if (state != null && !state.isBlank()) {
                redisTemplate.delete(redisKey(state));
            }
            return;
        }

        try {
            String serializedRequest = objectMapper.writeValueAsString(
                    StoredAuthorizationRequest.from(authorizationRequest));
            redisTemplate.opsForValue().set(
                    redisKey(authorizationRequest.getState()), serializedRequest, authorizationRequestTtl);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Could not serialize OAuth2 authorization request", exception);
        }
    }

    @Override
    public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request,
            HttpServletResponse response) {
        String state = request.getParameter(STATE_PARAMETER);
        if (state == null || state.isBlank()) {
            return null;
        }

        String serializedRequest = redisTemplate.opsForValue().getAndDelete(redisKey(state));
        if (serializedRequest == null) {
            return null;
        }

        try {
            StoredAuthorizationRequest stored = objectMapper.readValue(
                    serializedRequest, StoredAuthorizationRequest.class);
            return stored.toAuthorizationRequest();
        } catch (JsonProcessingException exception) {
            log.warn("Could not deserialize OAuth2 authorization request from Redis", exception);
            return null;
        }
    }

    private String redisKey(String state) {
        try {
            byte[] digest = MessageDigest.getInstance(STATE_HASH_ALGORITHM)
                    .digest(state.getBytes(StandardCharsets.UTF_8));
            return REDIS_KEY_PREFIX + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private record StoredAuthorizationRequest(
            String authorizationUri,
            String clientId,
            String redirectUri,
            Set<String> scopes,
            String state,
            Map<String, Object> additionalParameters,
            Map<String, Object> attributes) {

        private static StoredAuthorizationRequest from(OAuth2AuthorizationRequest request) {
            return new StoredAuthorizationRequest(
                    request.getAuthorizationUri(),
                    request.getClientId(),
                    request.getRedirectUri(),
                    request.getScopes(),
                    request.getState(),
                    request.getAdditionalParameters(),
                    request.getAttributes());
        }

        private OAuth2AuthorizationRequest toAuthorizationRequest() {
            return OAuth2AuthorizationRequest.authorizationCode()
                    .authorizationUri(authorizationUri)
                    .clientId(clientId)
                    .redirectUri(redirectUri)
                    .scopes(scopes)
                    .state(state)
                    .additionalParameters(additionalParameters)
                    .attributes(attributes)
                    .build();
        }
    }
}
