package com.onlinejudge.submission.api.dto;

import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.common.domain.Language;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.submission.domain.Submission;

public record SubmissionResponse(
        UUID id,
        UUID userId,
        UUID problemId,
        UUID contestId,
        Language language,
        String code,
        SubmissionStatus status,
        Integer executionTimeMs,
        Integer memoryUsedKb,
        String errorMessage,
        UUID testSetId,
        Instant createdAt,
        Instant updatedAt) {

    public static SubmissionResponse from(Submission s) {
        return new SubmissionResponse(s.getId(), s.getUserId(), s.getProblemId(), s.getContestId(),
                s.getLanguage(), s.getCode(), s.getStatus(), s.getExecutionTimeMs(), s.getMemoryUsedKb(),
                s.getErrorMessage(), s.getTestSetId(), s.getCreatedAt(), s.getUpdatedAt());
    }
}
