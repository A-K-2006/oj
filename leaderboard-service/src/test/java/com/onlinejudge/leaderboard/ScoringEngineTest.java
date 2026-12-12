package com.onlinejudge.leaderboard;

import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.common.messaging.LeaderboardUpdate;
import com.onlinejudge.leaderboard.client.ContestTiming;
import com.onlinejudge.leaderboard.domain.Standing;
import com.onlinejudge.leaderboard.service.ScoringEngine;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ScoringEngineTest {

    static final Instant START = Instant.parse("2026-12-01T10:00:00Z");
    static final UUID CONTEST = UUID.randomUUID();
    static final UUID USER_A = UUID.randomUUID();
    static final UUID USER_B = UUID.randomUUID();
    static final UUID P1 = UUID.randomUUID();
    static final UUID P2 = UUID.randomUUID();

    @Test
    void handComputedIcpcFixture() {
        Standing a = standing(USER_A);
        // WA at minute 3, then AC at minute 10 on P1: penalty 10 + 20 = 30
        ScoringEngine.apply(a, event(USER_A, P1, false, "WA", 3), START, Instant.now());
        ScoringEngine.apply(a, event(USER_A, P1, true, "AC", 10), START, Instant.now());
        assertThat(a.getSolved()).isEqualTo(1);
        assertThat(a.getPenaltyMinutes()).isEqualTo(30);
        // AC at minute 5 on P2: total penalty 35, solved 2
        ScoringEngine.apply(a, event(USER_A, P2, true, "AC", 5), START, Instant.now());
        assertThat(a.getSolved()).isEqualTo(2);
        assertThat(a.getPenaltyMinutes()).isEqualTo(35);
        assertThat(a.getPerProblem().get(P1.toString()).solveMinute()).isEqualTo(10);
        assertThat(a.getPerProblem().get(P1.toString()).attempts()).isEqualTo(1);

        Standing b = standing(USER_B);
        ScoringEngine.apply(b, event(USER_B, P1, true, "AC", 4), START, Instant.now());
        assertThat(b.getSolved()).isEqualTo(1);
        assertThat(b.getPenaltyMinutes()).isEqualTo(4);
        // A outranks B: more solves; score = solved*1e9 - penalty
        assertThat(2 * 1_000_000_000L - a.getPenaltyMinutes())
                .isGreaterThan(1_000_000_000L - b.getPenaltyMinutes());
    }

    @Test
    void ceAndSystemErrorAreNotAttempts() {
        Standing s = standing(USER_A);
        assertThat(ScoringEngine.apply(s, event(USER_A, P1, false, "CE", 2), START, Instant.now())).isFalse();
        assertThat(ScoringEngine.apply(s, event(USER_A, P1, false, "SYSTEM_ERROR", 3), START, Instant.now())).isFalse();
        assertThat(ScoringEngine.apply(s, event(USER_A, P1, false, "REJECTED", 4), START, Instant.now())).isFalse();
        ScoringEngine.apply(s, event(USER_A, P1, true, "AC", 10), START, Instant.now());
        assertThat(s.getPenaltyMinutes()).isEqualTo(10);
        assertThat(s.getPerProblem().get(P1.toString()).attempts()).isZero();
    }

    @Test
    void nullStatusCountsAsWrongAttempt() {
        Standing s = standing(USER_A);
        ScoringEngine.apply(s, event(USER_A, P1, false, null, 3), START, Instant.now());
        ScoringEngine.apply(s, event(USER_A, P1, true, "AC", 10), START, Instant.now());
        assertThat(s.getPenaltyMinutes()).isEqualTo(30);
    }

    @Test
    void eventsAfterFirstAcAreIgnored() {
        Standing s = standing(USER_A);
        ScoringEngine.apply(s, event(USER_A, P1, true, "AC", 10), START, Instant.now());
        assertThat(ScoringEngine.apply(s, event(USER_A, P1, false, "WA", 12), START, Instant.now())).isFalse();
        assertThat(ScoringEngine.apply(s, event(USER_A, P1, true, "AC", 15), START, Instant.now())).isFalse();
        assertThat(s.getSolved()).isEqualTo(1);
        assertThat(s.getPenaltyMinutes()).isEqualTo(10);
    }

    @Test
    void submissionBeforeStartClampsToMinuteZero() {
        Standing s = standing(USER_A);
        ScoringEngine.apply(s, event(USER_A, P1, true, "AC", -5), START, Instant.now());
        assertThat(s.getPenaltyMinutes()).isZero();
        assertThat(s.getPerProblem().get(P1.toString()).solveMinute()).isZero();
    }

    @Test
    void freezeWindowBoundaries() {
        Instant end = Instant.parse("2026-12-01T12:00:00Z");
        ContestTiming timing = new ContestTiming(START, end, 30, "RUNNING");
        assertThat(timing.frozenAt(end.minusSeconds(30 * 60))).isTrue();
        assertThat(timing.frozenAt(end.minusSeconds(30 * 60 + 1))).isFalse();
        assertThat(timing.frozenAt(end.minusSeconds(1))).isTrue();
        assertThat(timing.frozenAt(end)).isFalse();
        assertThat(timing.endedAt(end)).isTrue();
        assertThat(new ContestTiming(START, end, 0, "RUNNING").frozenAt(end.minusSeconds(1))).isFalse();
    }

    private Standing standing(UUID userId) {
        Standing standing = new Standing();
        standing.setContestId(CONTEST);
        standing.setUserId(userId);
        standing.setUpdatedAt(Instant.now());
        return standing;
    }

    private LeaderboardUpdate event(UUID userId, UUID problemId, boolean accepted, String status, long minute) {
        return new LeaderboardUpdate(UUID.randomUUID(), CONTEST, userId, problemId, accepted, 1,
                START.plusSeconds(60 * minute), "trace-test", status);
    }
}
