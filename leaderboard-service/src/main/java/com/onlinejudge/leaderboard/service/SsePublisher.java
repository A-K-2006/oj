package com.onlinejudge.leaderboard.service;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.leaderboard.client.ContestTiming;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class SsePublisher {

    private static final Logger log = LoggerFactory.getLogger(SsePublisher.class);

    private final Set<UUID> dirty = ConcurrentHashMap.newKeySet();
    private final StringRedisTemplate redis;
    private final ContestTimingCache timings;
    private final ObjectMapper mapper;

    public SsePublisher(StringRedisTemplate redis, ContestTimingCache timings, ObjectMapper mapper) {
        this.redis = redis;
        this.timings = timings;
        this.mapper = mapper;
    }

    public void markDirty(UUID contestId) {
        dirty.add(contestId);
    }

    @Scheduled(fixedDelay = 1000)
    public void flush() {
        for (UUID contestId : Set.copyOf(dirty)) {
            try {
                ContestTiming timing = timings.get(contestId);
                String version = redis.opsForValue().get(RedisStandingsStore.versionKey(contestId));
                String payload = mapper.writeValueAsString(Map.of(
                        "contestId", contestId.toString(),
                        "version", version == null ? 0L : Long.parseLong(version),
                        "frozen", timing.frozenAt(Instant.now())));
                redis.convertAndSend("sse:contest:" + contestId, payload);
                dirty.remove(contestId);
            } catch (Exception e) {
                log.warn("sse publish failed for contest {}, will retry", contestId, e);
            }
        }
    }
}
