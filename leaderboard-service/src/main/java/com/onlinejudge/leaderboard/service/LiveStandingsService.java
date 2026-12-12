package com.onlinejudge.leaderboard.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.onlinejudge.leaderboard.api.dto.LiveStandings;
import com.onlinejudge.leaderboard.api.dto.StandingsRow;
import com.onlinejudge.leaderboard.client.ContestTiming;
import com.onlinejudge.leaderboard.domain.Standing;
import com.onlinejudge.leaderboard.repo.StandingRepository;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

@Service
public class LiveStandingsService {

    private final StringRedisTemplate redis;
    private final StandingRepository standings;
    private final ContestTimingCache timings;
    private final RebuildService rebuild;

    public LiveStandingsService(StringRedisTemplate redis, StandingRepository standings,
                                ContestTimingCache timings, RebuildService rebuild) {
        this.redis = redis;
        this.standings = standings;
        this.timings = timings;
        this.rebuild = rebuild;
    }

    public LiveStandings live(UUID contestId) {
        ContestTiming timing = timings.get(contestId);
        Instant now = Instant.now();
        if (timing.endedAt(now) && Boolean.TRUE.equals(redis.hasKey(RedisStandingsStore.dirtyKey(contestId)))) {
            rebuild.rebuild(contestId);
        }
        Set<ZSetOperations.TypedTuple<String>> tuples =
                redis.opsForZSet().reverseRangeWithScores(RedisStandingsStore.zsetKey(contestId), 0, -1);
        List<ZSetOperations.TypedTuple<String>> ordered = new ArrayList<>(tuples == null ? Set.of() : tuples);
        ordered.sort(Comparator.comparingDouble(
                (ZSetOperations.TypedTuple<String> t) -> t.getScore() == null ? 0 : t.getScore()).reversed()
                .thenComparing(ZSetOperations.TypedTuple::getValue));
        Map<UUID, Standing> mirror = standings.findByContestId(contestId).stream()
                .collect(Collectors.toMap(Standing::getUserId, Function.identity()));
        List<StandingsRow> rows = new ArrayList<>();
        for (int i = 0; i < ordered.size(); i++) {
            ZSetOperations.TypedTuple<String> tuple = ordered.get(i);
            double score = tuple.getScore() == null ? 0 : tuple.getScore();
            int solved = (int) Math.ceil(score / RedisStandingsStore.SCORE_SCALE);
            long penalty = (long) (solved * (double) RedisStandingsStore.SCORE_SCALE - score);
            UUID userId = UUID.fromString(tuple.getValue());
            Standing detail = mirror.get(userId);
            rows.add(new StandingsRow(i + 1, userId, solved, penalty,
                    detail == null ? Map.of() : detail.getPerProblem()));
        }
        String version = redis.opsForValue().get(RedisStandingsStore.versionKey(contestId));
        return new LiveStandings(contestId, version == null ? 0 : Long.parseLong(version),
                timing.frozenAt(now), rows);
    }
}
