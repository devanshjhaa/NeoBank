package com.neobank.common.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

@Service
public class RateLimitService {

    private static final DefaultRedisScript<Long> INCREMENT_WITH_EXPIRY = new DefaultRedisScript<>("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return count
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RateLimitProperties properties;

    public RateLimitService(StringRedisTemplate redis, RateLimitProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    public boolean allow(String bucket, String subject, RateLimitProperties.Limit limit, boolean premium) {
        int maximum = premium
                ? Math.multiplyExact(limit.requests(), properties.premiumMultiplier())
                : limit.requests();
        Long count = redis.execute(
                INCREMENT_WITH_EXPIRY,
                List.of("rate-limit:" + bucket + ":" + hash(subject)),
                Long.toString(limit.window().toMillis()));
        if (count == null) {
            throw new IllegalStateException("Redis did not return a rate-limit count");
        }
        return count <= maximum;
    }

    private String hash(String subject) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(subject.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
