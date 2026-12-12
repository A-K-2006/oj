package com.onlinejudge.problem.api.dto;

import java.util.List;

import com.onlinejudge.problem.domain.ComparisonMode;
import com.onlinejudge.problem.domain.Difficulty;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateProblemRequest(
        @NotBlank @Pattern(regexp = "^[a-z0-9][a-z0-9-]{2,79}$") String slug,
        @NotBlank @Size(max = 200) String title,
        @NotBlank String statementMd,
        @NotNull Difficulty difficulty,
        @Min(100) @Max(60000) Integer timeLimitMs,
        @Min(16384) @Max(1048576) Integer memoryLimitKb,
        ComparisonMode comparisonMode,
        List<@NotBlank @Size(max = 32) String> tags,
        Boolean published) {
}
