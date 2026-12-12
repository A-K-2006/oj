package com.onlinejudge.notification.client;

import java.time.Instant;

public record ContestTimingView(Instant startTime, Instant endTime, int freezeMinutes, String status) {

    public boolean frozenAt(Instant now) {
        return freezeMinutes > 0
                && !now.isBefore(endTime.minusSeconds(60L * freezeMinutes))
                && now.isBefore(endTime);
    }

    public boolean endedAt(Instant now) {
        return !now.isBefore(endTime);
    }
}
