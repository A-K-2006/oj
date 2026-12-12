package com.onlinejudge.gateway.config;

import com.onlinejudge.gateway.ratelimit.TieredRedisRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitConfigTest {

    @Test
    void userTierGetsDoubleTheAnonymousBudget() {
        TieredRedisRateLimiter limiter = new RateLimitConfig().tieredRateLimiter();
        RedisRateLimiter.Config user = limiter.getConfig().get("user-tier");
        RedisRateLimiter.Config anon = limiter.getConfig().get("anon-tier");
        assertThat(user.getReplenishRate()).isEqualTo(2 * anon.getReplenishRate());
        assertThat(user.getBurstCapacity()).isEqualTo(2 * anon.getBurstCapacity());
        assertThat(user.getRequestedTokens()).isEqualTo(1);
        assertThat(anon.getRequestedTokens()).isEqualTo(1);
    }
}
