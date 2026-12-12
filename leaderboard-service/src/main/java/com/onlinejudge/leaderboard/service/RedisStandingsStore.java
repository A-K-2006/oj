package com.onlinejudge.leaderboard.service;

import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.leaderboard.client.ContestTiming;
import com.onlinejudge.leaderboard.domain.Standing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
public class RedisStandingsStore {

    public static final long SCORE_SCALE = 1_000_000_000L;

    private static final Logger log = LoggerFactory.getLogger(RedisStandingsStore.class);

    private final StringRedisTemplate redis;
    private final SsePublisher publisher;

    public RedisStandingsStore(StringRedisTemplate redis, SsePublisher publisher) {
        this.redis = redis;
        this.publisher = publisher;
    }

    public static String zsetKey(UUID contestId) {
        return "lb:" + contestId;
    }

    public static String versionKey(UUID contestId) {
        return "lb:ver:" + contestId;
    }

    public static String dirtyKey(UUID contestId) {
        return "lb:dirty:" + contestId;
    }

    public static double score(int solved, long penaltyMinutes) {
        return solved * (double) SCORE_SCALE - penaltyMinutes;
    }

    public void applyUpdate(Standing standing, ContestTiming timing) {
        UUID contestId = standing.getContestId();
        try {
            if (timing.frozenAt(Instant.now())) {
                // frozen: mirror already committed, ZSET stays the frozen snapshot
                redis.opsForValue().set(dirtyKey(contestId), "1");
            } else {
                redis.opsForZSet().add(zsetKey(contestId), standing.getUserId().toString(),
                        score(standing.getSolved(), standing.getPenaltyMinutes()));
                redis.opsForValue().increment(versionKey(contestId));
                publisher.markDirty(contestId);
            }
        } catch (Exception e) {
            // Postgres mirror is authoritative; a failed ZSET write is repaired by rebuild
            log.error("redis standings update failed for contest {} user {}",
                    contestId, standing.getUserId(), e);
        }
    }
}
