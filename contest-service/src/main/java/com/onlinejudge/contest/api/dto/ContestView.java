package com.onlinejudge.contest.api.dto;

import java.time.Instant;
import java.util.UUID;

public record ContestView(
        UUID id,
        String name,
        Instant startTime,
        Instant endTime,
        int freezeMinutes,
        String status) {
}
