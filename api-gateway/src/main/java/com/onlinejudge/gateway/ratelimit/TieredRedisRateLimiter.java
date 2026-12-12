package com.onlinejudge.gateway.ratelimit;

import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import reactor.core.publisher.Mono;

public class TieredRedisRateLimiter extends RedisRateLimiter {

    // the int-ctor resolves ReactiveStringRedisTemplate + the Lua script from the
    // application context (ApplicationContextAware), honoring spring.data.redis.*
    public TieredRedisRateLimiter(int defaultReplenishRate, int defaultBurstCapacity) {
        super(defaultReplenishRate, defaultBurstCapacity);
    }

    @Override
    public Mono<Response> isAllowed(String routeId, String id) {
        // one stock RedisRateLimiter holds a single replenish/burst config; route the key
        // to a synthetic tier id so users and anonymous IPs get different limits
        String tier = id.startsWith("user:") ? "user-tier" : "anon-tier";
        return super.isAllowed(tier, id);
    }
}
