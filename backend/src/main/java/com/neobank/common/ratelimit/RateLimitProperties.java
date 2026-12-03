package com.neobank.common.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Objects;

@ConfigurationProperties(prefix = "app.rate-limit")
public record RateLimitProperties(
        Limit general,
        Limit otp,
        Limit chat,
        Limit financialWrite,
        int premiumMultiplier) {

    public RateLimitProperties {
        Objects.requireNonNull(general, "general rate limit is required");
        Objects.requireNonNull(otp, "OTP rate limit is required");
        Objects.requireNonNull(chat, "chat rate limit is required");
        Objects.requireNonNull(financialWrite, "financial write rate limit is required");
        if (premiumMultiplier < 1) {
            throw new IllegalArgumentException("premium rate-limit multiplier must be at least 1");
        }
    }

    public record Limit(int requests, Duration window) {
        public Limit {
            Objects.requireNonNull(window, "rate-limit window is required");
            if (requests < 1 || window.isNegative() || window.isZero() || window.toMillis() < 1) {
                throw new IllegalArgumentException("rate-limit requests and window must be positive");
            }
        }
    }
}
