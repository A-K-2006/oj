package com.onlinejudge.problem.api.dto;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.problem.domain.Difficulty;
import com.onlinejudge.problem.domain.Problem;

public record ProblemSummaryResponse(UUID id, String slug, String title, Difficulty difficulty, List<String> tags) {

    public static ProblemSummaryResponse from(Problem problem) {
        return new ProblemSummaryResponse(problem.getId(), problem.getSlug(), problem.getTitle(),
                problem.getDifficulty(), problem.getTags().stream().map(t -> t.getName()).sorted().toList());
    }
}
