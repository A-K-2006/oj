package com.onlinejudge.contest.api.dto;

import java.time.Instant;

public record ContestTimingResponse(
        Instant startTime,
        Instant endTime,
        int freezeMinutes,
        String status) {
}
