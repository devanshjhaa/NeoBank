package com.neobank.auth;

import com.neobank.auth.otp.OtpService;
import com.neobank.common.ratelimit.RateLimitProperties;
import com.neobank.common.ratelimit.RateLimitService;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.mail.javamail.JavaMailSender;

@TestConfiguration
public class TestOtpConfig {

    @Bean
    public OtpService otpService(StringRedisTemplate redis, JavaMailSender mailSender,
                                 RateLimitService rateLimitService, RateLimitProperties properties) {
        return new OtpService(redis, mailSender, rateLimitService, properties) {

            @Override
            public void sendOtp(String email, String phone) {
            }

            @Override
            public boolean verifyOtp(String phone, String otp) {
                return true;
            }
        };
    }
}