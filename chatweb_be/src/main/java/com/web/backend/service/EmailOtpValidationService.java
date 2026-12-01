package com.web.backend.service;

import com.web.backend.common.OtpType;
import com.web.backend.kafka.payload.EmailPayload;
import com.web.backend.model.redis.RegisterData;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Objects;

@Service
@RequiredArgsConstructor
public class EmailOtpValidationService {

    private static final String REGISTER_PREFIX_STRING = "register:";
    private static final String OTP_PREFIX_STRING = "otp:";
    private static final String DELIMITER_COLON_STRING = ":";

    private final RedisTemplate<String, Object> redisTemplate;

    public boolean isCurrent(EmailPayload event) {
        if (event == null || !StringUtils.hasText(event.otpRedisKey()) || !StringUtils.hasText(event.otp())
                || !StringUtils.hasText(event.to()) || !StringUtils.hasText(event.name())) {
            return false;
        }

        String key = event.otpRedisKey();
        boolean registration = key.equals(REGISTER_PREFIX_STRING + event.to());
        boolean passwordReset = key.equals(otpKey(OtpType.PASSWORD_RESET, event.name()));
        boolean emailChange = key.equals(otpKey(OtpType.EMAIL_CHANGE, event.name()));
        boolean phoneChange = key.equals(otpKey(OtpType.PHONE_CHANGE, event.name()));
        if (!registration && !passwordReset && !emailChange && !phoneChange) {
            return false;
        }

        Object current = redisTemplate.opsForValue().get(key);
        if (registration) {
            return current instanceof RegisterData data
                    && Objects.equals(event.otp(), data.getOtp())
                    && Objects.equals(event.to(), data.getEmail())
                    && Objects.equals(event.name(), data.getUsername());
        }
        if (!(current instanceof String value)) {
            return false;
        }
        if (passwordReset) {
            return event.otp().equals(value);
        }

        String[] parts = value.split(DELIMITER_COLON_STRING, 2);
        return parts.length == 2 && event.otp().equals(parts[0]) && StringUtils.hasText(parts[1])
                && (!emailChange || event.to().equals(parts[1]));
    }

    private String otpKey(OtpType type, String username) {
        return OTP_PREFIX_STRING + type.name() + DELIMITER_COLON_STRING + username;
    }
}
