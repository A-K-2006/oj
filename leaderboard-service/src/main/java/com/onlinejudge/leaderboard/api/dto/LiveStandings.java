package com.onlinejudge.leaderboard.api.dto;

import java.util.List;
import java.util.UUID;

public record LiveStandings(
        UUID contestId,
        long version,
        boolean frozen,
        List<StandingsRow> rows) {
}
