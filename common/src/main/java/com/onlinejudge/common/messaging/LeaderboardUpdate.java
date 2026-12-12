package com.onlinejudge.common.messaging;

import java.time.Instant;
import java.util.UUID;

public record LeaderboardUpdate(
        UUID eventId,
        UUID contestId,
        UUID userId,
        UUID problemId,
        boolean accepted,
        int attemptNumber,
        Instant submittedAt,
        String traceId,
        String status) {
}
