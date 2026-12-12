package com.onlinejudge.problem.api;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.problem.api.dto.InternalProblemResponse;
import com.onlinejudge.problem.api.dto.InternalTestSetResponse;
import com.onlinejudge.problem.service.ProblemService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal")
public class InternalProblemController {

    private final ProblemService problemService;

    public InternalProblemController(ProblemService problemService) {
        this.problemService = problemService;
    }

    @GetMapping("/problems/{id}")
    public ApiResponse<InternalProblemResponse> problem(@PathVariable UUID id) {
        return ApiResponse.ok(problemService.internalProblem(id));
    }

    @GetMapping("/test-sets/{id}")
    public ApiResponse<InternalTestSetResponse> testSet(@PathVariable UUID id) {
        return ApiResponse.ok(problemService.internalTestSet(id));
    }
}
