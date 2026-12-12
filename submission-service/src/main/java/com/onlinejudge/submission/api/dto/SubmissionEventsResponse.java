package com.onlinejudge.submission.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;

public record SubmissionEventsResponse(
        UUID id,
        UUID userId,
        UUID contestId,
        String status,
        List<EventView> events) {

    public record EventView(int seq, String status, JsonNode detail, Instant createdAt) {
    }
}
