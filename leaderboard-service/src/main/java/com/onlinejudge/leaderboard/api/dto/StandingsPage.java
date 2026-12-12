package com.onlinejudge.leaderboard.api.dto;

import java.util.List;
import java.util.UUID;

public record StandingsPage(
        UUID contestId,
        int page,
        int size,
        long total,
        List<StandingsRow> rows) {
}
