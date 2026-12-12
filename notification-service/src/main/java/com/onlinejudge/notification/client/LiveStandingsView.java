package com.onlinejudge.notification.client;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public record LiveStandingsView(
        UUID contestId,
        long version,
        boolean frozen,
        List<RowView> rows) {

    public record RowView(int rank, UUID userId, int solved, long penaltyMinutes, Map<String, Object> perProblem) {
    }
}
