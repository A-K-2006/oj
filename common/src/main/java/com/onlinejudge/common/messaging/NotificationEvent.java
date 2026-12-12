package com.onlinejudge.common.messaging;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record NotificationEvent(
        UUID eventId,
        UUID userId,
        String type,
        Map<String, Object> payload,
        Instant occurredAt,
        String traceId) {
}
