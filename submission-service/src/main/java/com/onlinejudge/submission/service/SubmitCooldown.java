package com.onlinejudge.submission.service;

import java.time.Duration;
import java.util.UUID;

import com.onlinejudge.common.exception.RateLimitedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
public class SubmitCooldown {

    private static final Logger log = LoggerFactory.getLogger(SubmitCooldown.class);

    private final StringRedisTemplate redis;
    private final int seconds;

    public SubmitCooldown(StringRedisTemplate redis,
                          @Value("${judge.submissions.cooldown-seconds:5}") int seconds) {
        this.redis = redis;
        this.seconds = seconds;
    }

    public void check(UUID userId) {
        if (seconds <= 0) {
            return;
        }
        String key = "submit:cooldown:" + userId;
        Long count;
        try {
            count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redis.expire(key, Duration.ofSeconds(seconds));
            }
        } catch (Exception e) {
            // fail-open: cooldown is abuse mitigation, not a correctness invariant
            log.warn("cooldown check failed for {}, allowing submission", userId, e);
            return;
        }
        if (count != null && count > 1L) {
            throw new RateLimitedException("one submission per " + seconds + " seconds");
        }
    }
}
