package com.onlinejudge.gateway.config;

import java.util.Map;

import com.onlinejudge.gateway.ratelimit.TieredRedisRateLimiter;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RateLimitConfig {

    @Bean("tieredRateLimiter")
    public TieredRedisRateLimiter tieredRateLimiter() {
        TieredRedisRateLimiter limiter = new TieredRedisRateLimiter(10, 20);
        Map<String, RedisRateLimiter.Config> tiers = limiter.getConfig();
        tiers.put("user-tier", new RedisRateLimiter.Config()
                .setReplenishRate(20).setBurstCapacity(40).setRequestedTokens(1));
        tiers.put("anon-tier", new RedisRateLimiter.Config()
                .setReplenishRate(10).setBurstCapacity(20).setRequestedTokens(1));
        return limiter;
    }
}
