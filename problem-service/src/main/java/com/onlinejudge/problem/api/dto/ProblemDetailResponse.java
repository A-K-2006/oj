package com.onlinejudge.problem.api.dto;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.problem.domain.ComparisonMode;
import com.onlinejudge.problem.domain.Difficulty;

public record ProblemDetailResponse(
        UUID id,
        String slug,
        String title,
        String statementMd,
        Difficulty difficulty,
        int timeLimitMs,
        int memoryLimitKb,
        ComparisonMode comparisonMode,
        List<String> tags,
        List<SampleResponse> samples,
        Integer testSetVersion) {
}
