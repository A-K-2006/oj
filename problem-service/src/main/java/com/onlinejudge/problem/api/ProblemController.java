package com.onlinejudge.problem.api;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.exception.BadRequestException;
import com.onlinejudge.common.security.AuthContext;
import com.onlinejudge.common.security.AuthContextHolder;
import com.onlinejudge.problem.api.dto.CreateProblemRequest;
import com.onlinejudge.problem.api.dto.PageResponse;
import com.onlinejudge.problem.api.dto.ProblemDetailResponse;
import com.onlinejudge.problem.api.dto.ProblemSummaryResponse;
import com.onlinejudge.problem.api.dto.TestSetResponse;
import com.onlinejudge.problem.api.dto.UpdateProblemRequest;
import com.onlinejudge.problem.domain.Difficulty;
import com.onlinejudge.problem.service.ProblemService;
import com.onlinejudge.problem.service.TestSetService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/problems")
public class ProblemController {

    private final ProblemService problemService;
    private final TestSetService testSetService;

    public ProblemController(ProblemService problemService, TestSetService testSetService) {
        this.problemService = problemService;
        this.testSetService = testSetService;
    }

    @GetMapping
    public ApiResponse<PageResponse<ProblemSummaryResponse>> list(
            @RequestParam(required = false) Difficulty difficulty,
            @RequestParam(required = false) String tag,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new BadRequestException("invalid pagination parameters");
        }
        return ApiResponse.ok(problemService.list(difficulty, tag, page, size));
    }

    @GetMapping("/{slug}")
    public ApiResponse<ProblemDetailResponse> detail(@PathVariable String slug) {
        AuthContext context = AuthContextHolder.get();
        return ApiResponse.ok(problemService.detailBySlug(slug, context == null ? null : context.role()));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ProblemDetailResponse> create(@Valid @RequestBody CreateProblemRequest request) {
        return ApiResponse.ok(problemService.create(request, AuthContextHolder.requireAdmin().userId()));
    }

    @PutMapping("/{id}")
    public ApiResponse<ProblemDetailResponse> update(@PathVariable UUID id,
                                                     @Valid @RequestBody UpdateProblemRequest request) {
        AuthContextHolder.requireAdmin();
        return ApiResponse.ok(problemService.update(id, request));
    }

    @PostMapping("/{id}/test-sets")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<TestSetResponse> uploadTestSet(@PathVariable UUID id,
                                                      @RequestParam("file") MultipartFile file,
                                                      @RequestParam(defaultValue = "1") int sampleCount) {
        AuthContextHolder.requireAdmin();
        if (file.isEmpty()) {
            throw new BadRequestException("empty upload");
        }
        try {
            return ApiResponse.ok(testSetService.upload(id, file.getBytes(), sampleCount));
        } catch (IOException e) {
            throw new BadRequestException("unreadable upload");
        }
    }

    @GetMapping("/{id}/test-sets")
    public ApiResponse<List<TestSetResponse>> testSets(@PathVariable UUID id) {
        AuthContextHolder.requireAdmin();
        return ApiResponse.ok(problemService.testSets(id));
    }
}
