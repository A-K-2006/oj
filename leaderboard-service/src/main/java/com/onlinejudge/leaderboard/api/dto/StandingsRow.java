package com.onlinejudge.leaderboard.api.dto;

import java.util.Map;
import java.util.UUID;

import com.onlinejudge.leaderboard.domain.ProblemState;

public record StandingsRow(
        int rank,
        UUID userId,
        int solved,
        long penaltyMinutes,
        Map<String, ProblemState> perProblem) {
}
