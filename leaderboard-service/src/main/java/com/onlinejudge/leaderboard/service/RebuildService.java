package com.onlinejudge.leaderboard.service;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.leaderboard.domain.Standing;
import com.onlinejudge.leaderboard.repo.StandingRepository;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class RebuildService {

    private final StandingRepository standings;
    private final StringRedisTemplate redis;
    private final SsePublisher publisher;

    public RebuildService(StandingRepository standings, StringRedisTemplate redis, SsePublisher publisher) {
        this.standings = standings;
        this.redis = redis;
        this.publisher = publisher;
    }

    public int rebuild(UUID contestId) {
        List<Standing> rows = standings.findByContestId(contestId);
        redis.delete(RedisStandingsStore.zsetKey(contestId));
        for (Standing row : rows) {
            redis.opsForZSet().add(RedisStandingsStore.zsetKey(contestId), row.getUserId().toString(),
                    RedisStandingsStore.score(row.getSolved(), row.getPenaltyMinutes()));
        }
        redis.opsForValue().increment(RedisStandingsStore.versionKey(contestId));
        redis.delete(RedisStandingsStore.dirtyKey(contestId));
        publisher.markDirty(contestId);
        return rows.size();
    }
}
