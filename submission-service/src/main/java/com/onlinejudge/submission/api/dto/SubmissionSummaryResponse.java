package com.onlinejudge.submission.api.dto;

import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.common.domain.Language;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.submission.domain.Submission;

public record SubmissionSummaryResponse(
        UUID id,
        UUID problemId,
        UUID contestId,
        Language language,
        SubmissionStatus status,
        Integer executionTimeMs,
        Integer memoryUsedKb,
        Instant createdAt) {

    public static SubmissionSummaryResponse from(Submission s) {
        return new SubmissionSummaryResponse(s.getId(), s.getProblemId(), s.getContestId(), s.getLanguage(),
                s.getStatus(), s.getExecutionTimeMs(), s.getMemoryUsedKb(), s.getCreatedAt());
    }
}
