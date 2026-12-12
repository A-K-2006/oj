package com.onlinejudge.notification.sse;

import java.util.UUID;

import com.onlinejudge.common.exception.UnauthorizedException;
import com.onlinejudge.common.security.TokenUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
public class StreamTokenService {

    private final StringRedisTemplate redis;

    public StreamTokenService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public UUID consume(String token) {
        if (token == null || token.isBlank()) {
            throw new UnauthorizedException("stream token required");
        }
        // GETDEL: single use, atomic — a leaked token dies on first replay
        String userId = redis.opsForValue().getAndDelete("sse:token:" + TokenUtils.sha256Hex(token));
        if (userId == null) {
            throw new UnauthorizedException("invalid or expired stream token");
        }
        return UUID.fromString(userId);
    }
}
