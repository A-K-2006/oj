package com.onlinejudge.contest.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ContestDetail(
        UUID id,
        String name,
        Instant startTime,
        Instant endTime,
        int freezeMinutes,
        String status,
        List<ProblemView> problems) {

    public record ProblemView(String label, int ordinal, UUID problemId) {
    }
}
