package com.neobank.common.ratelimit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RateLimitServiceTest {

    private StringRedisTemplate redis;
    private RateLimitProperties properties;
    private RateLimitService rateLimitService;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        properties = new RateLimitProperties(
                new RateLimitProperties.Limit(60, Duration.ofMinutes(1)),
                new RateLimitProperties.Limit(5, Duration.ofMinutes(15)),
                new RateLimitProperties.Limit(10, Duration.ofMinutes(1)),
                new RateLimitProperties.Limit(20, Duration.ofMinutes(1)),
                2);
        rateLimitService = new RateLimitService(redis, properties);
    }

    @Test
    void allowsRequestsAtConfiguredLimit() {
        stubCounter(5L);

        assertThat(rateLimitService.allow("otp", "phone:123", properties.otp(), false)).isTrue();
    }

    @Test
    void rejectsRequestsAbovePremiumAdjustedLimit() {
        stubCounter(21L);

        assertThat(rateLimitService.allow("chat", "user:42", properties.chat(), true)).isFalse();
    }

    private void stubCounter(Long count) {
        when(redis.execute(
                ArgumentMatchers.<RedisScript<Long>>any(),
                ArgumentMatchers.<List<String>>any(),
                ArgumentMatchers.<Object[]>any()))
                .thenReturn(count);
    }
}
