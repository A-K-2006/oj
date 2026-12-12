package com.onlinejudge.problem.api.dto;

import java.util.UUID;

import com.onlinejudge.problem.domain.ComparisonMode;

public record InternalProblemResponse(
        UUID id,
        int timeLimitMs,
        int memoryLimitKb,
        ComparisonMode comparisonMode,
        UUID activeTestSetId,
        String storagePrefix,
        int numTests,
        boolean published) {
}
