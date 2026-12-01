package com.web.backend.service;

import com.web.backend.kafka.payload.EmailPayload;
import com.web.backend.model.redis.RegisterData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class EmailOtpValidationServiceTest {
    @Mock RedisTemplate<String, Object> redisTemplate;
    @Mock ValueOperations<String, Object> values;
    @InjectMocks EmailOtpValidationService validation;

    @BeforeEach
    void setUp() {
        lenient().when(redisTemplate.opsForValue()).thenReturn(values);
    }

    @ParameterizedTest
    @MethodSource("activeOtps")
    void acceptsTheCurrentCodeForEachSupportedPurpose(String key, Object current) {
        when(values.get(key)).thenReturn(current);
        assertThat(validation.isCurrent(event(key))).isTrue();
    }

    @ParameterizedTest
    @MethodSource("activeOtps")
    void skipsReplacedCodesForEachSupportedPurpose(String key, Object current) {
        if (current instanceof RegisterData data) data.setOtp("654321");
        else current = current.toString().replace("123456", "654321");
        when(values.get(key)).thenReturn(current);
        assertThat(validation.isCurrent(event(key))).isFalse();
    }

    @ParameterizedTest
    @MethodSource("activeOtps")
    void skipsExpiredOrConsumedKeys(String key, Object unused) {
        when(values.get(key)).thenReturn(null);
        assertThat(validation.isCurrent(event(key))).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
            "otp:EMAIL_CHANGE:user, 123456:other@example.com",
            "otp:EMAIL_CHANGE:user, 123456",
            "otp:PHONE_CHANGE:user, 123456",
            "otp:PHONE_CHANGE:user, 123456:",
            "otp:PASSWORD_RESET:user, 123456:unexpected"
    })
    void rejectsMalformedStateOrAChangedEmailRecipient(String key, String current) {
        when(values.get(key)).thenReturn(current);
        assertThat(validation.isCurrent(event(key))).isFalse();
    }

    @Test
    void rejectsRegistrationForADifferentAccount() {
        when(values.get("register:user@example.com")).thenReturn(RegisterData.builder()
                .username("other-user").email("user@example.com").otp("123456").build());
        assertThat(validation.isCurrent(event("register:user@example.com"))).isFalse();
    }

    @Test
    void rejectsRegistrationForADifferentRecipient() {
        when(values.get("register:user@example.com")).thenReturn(RegisterData.builder()
                .username("user").email("other@example.com").otp("123456").build());
        assertThat(validation.isCurrent(event("register:user@example.com"))).isFalse();
    }

    @Test
    void rejectsUnexpectedStoredTypes() {
        when(values.get("register:user@example.com")).thenReturn("123456");
        when(values.get("otp:PASSWORD_RESET:user")).thenReturn(new RegisterData());
        assertThat(validation.isCurrent(event("register:user@example.com"))).isFalse();
        assertThat(validation.isCurrent(event("otp:PASSWORD_RESET:user"))).isFalse();
    }

    @Test
    void doesNotGuessThePurposeOfLegacyOrMalformedEvents() {
        assertThat(validation.isCurrent(null)).isFalse();
        assertThat(validation.isCurrent(EmailPayload.createOtpEvent("user@example.com", "user", "123456"))).isFalse();
        assertThat(validation.isCurrent(event(""))).isFalse();
        assertThat(validation.isCurrent(event("arbitrary:redis:key"))).isFalse();
        assertThat(validation.isCurrent(event("otp:PASSWORD_RESET:other-user"))).isFalse();
        assertThat(validation.isCurrent(event("register:other@example.com"))).isFalse();
        assertThat(validation.isCurrent(EmailPayload.createOtpEvent("user@example.com", "user", " ",
                "otp:PASSWORD_RESET:user"))).isFalse();
        verifyNoInteractions(redisTemplate);
    }

    @Test
    void propagatesRedisFailuresInsteadOfTreatingAnUnknownCodeAsValid() {
        var failure = new DataAccessResourceFailureException("Redis unavailable");
        when(values.get("otp:PASSWORD_RESET:user")).thenThrow(failure);
        assertThatThrownBy(() -> validation.isCurrent(event("otp:PASSWORD_RESET:user"))).isSameAs(failure);
    }

    private EmailPayload event(String key) {
        return EmailPayload.createOtpEvent("user@example.com", "user", "123456", key);
    }

    private static Stream<Arguments> activeOtps() {
        return Stream.of(
                Arguments.of("register:user@example.com", RegisterData.builder()
                        .username("user").email("user@example.com").otp("123456").build()),
                Arguments.of("otp:PASSWORD_RESET:user", "123456"),
                Arguments.of("otp:EMAIL_CHANGE:user", "123456:user@example.com"),
                Arguments.of("otp:PHONE_CHANGE:user", "123456:0901234567"));
    }
}
