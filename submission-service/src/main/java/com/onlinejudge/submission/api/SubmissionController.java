package com.onlinejudge.submission.api;

import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.exception.BadRequestException;
import com.onlinejudge.common.security.AuthContext;
import com.onlinejudge.common.security.AuthContextHolder;
import com.onlinejudge.submission.api.dto.PageResponse;
import com.onlinejudge.submission.api.dto.SubmitRequest;
import com.onlinejudge.submission.api.dto.SubmissionResponse;
import com.onlinejudge.submission.api.dto.SubmissionSummaryResponse;
import com.onlinejudge.submission.service.SubmissionService;
import com.onlinejudge.submission.service.SubmissionService.SubmitOutcome;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/submissions")
public class SubmissionController {

    private final SubmissionService submissionService;

    public SubmissionController(SubmissionService submissionService) {
        this.submissionService = submissionService;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<SubmissionResponse>> submit(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody SubmitRequest request) {
        AuthContext context = AuthContextHolder.require();
        SubmitOutcome outcome = submissionService.submit(context.userId(), context.role(), idempotencyKey, request);
        HttpStatus status = outcome.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(status).body(ApiResponse.ok(SubmissionResponse.from(outcome.submission())));
    }

    @GetMapping("/{id}")
    public ApiResponse<SubmissionResponse> detail(@PathVariable UUID id) {
        AuthContext context = AuthContextHolder.require();
        return ApiResponse.ok(submissionService.detail(id, context.userId(), context.role()));
    }

    @GetMapping
    public ApiResponse<PageResponse<SubmissionSummaryResponse>> list(
            @RequestParam(required = false) UUID userId,
            @RequestParam(required = false) UUID problemId,
            @RequestParam(required = false) UUID contestId,
            @RequestParam(required = false) SubmissionStatus status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new BadRequestException("invalid pagination parameters");
        }
        AuthContext context = AuthContextHolder.require();
        return ApiResponse.ok(submissionService.list(context.userId(), context.role(), userId,
                problemId, contestId, status, page, size));
    }
}
