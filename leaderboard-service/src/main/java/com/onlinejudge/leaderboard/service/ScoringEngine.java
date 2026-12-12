package com.onlinejudge.leaderboard.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import com.onlinejudge.common.messaging.LeaderboardUpdate;
import com.onlinejudge.leaderboard.domain.ProblemState;
import com.onlinejudge.leaderboard.domain.Standing;

public final class ScoringEngine {

    private static final Set<String> PENALIZED = Set.of("WA", "TLE", "MLE", "RE", "PE");
    private static final long WRONG_PENALTY_MINUTES = 20;

    private ScoringEngine() {
    }

    public static boolean apply(Standing standing, LeaderboardUpdate event, Instant contestStart, Instant now) {
        String problemId = event.problemId().toString();
        ProblemState state = standing.getPerProblem()
                .getOrDefault(problemId, new ProblemState(0, false, null));
        if (state.solved()) {
            return false;
        }
        if (event.accepted()) {
            long minute = Math.max(0, Duration.between(contestStart, event.submittedAt()).toMinutes());
            standing.setSolved(standing.getSolved() + 1);
            standing.setPenaltyMinutes(standing.getPenaltyMinutes() + minute + WRONG_PENALTY_MINUTES * state.attempts());
            standing.getPerProblem().put(problemId, new ProblemState(state.attempts(), true, (int) minute));
        } else if (event.status() == null || PENALIZED.contains(event.status())) {
            standing.getPerProblem().put(problemId, new ProblemState(state.attempts() + 1, false, null));
        } else {
            // CE / SYSTEM_ERROR / REJECTED: not an attempt, no penalty
            return false;
        }
        standing.setUpdatedAt(now);
        return true;
    }
}
