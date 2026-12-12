package com.onlinejudge.problem.api.dto;

import java.util.List;

import com.onlinejudge.problem.domain.ComparisonMode;
import com.onlinejudge.problem.domain.Difficulty;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

public record UpdateProblemRequest(
        @Size(max = 200) String title,
        String statementMd,
        Difficulty difficulty,
        @Min(100) @Max(60000) Integer timeLimitMs,
        @Min(16384) @Max(1048576) Integer memoryLimitKb,
        ComparisonMode comparisonMode,
        List<String> tags,
        Boolean published) {
}
