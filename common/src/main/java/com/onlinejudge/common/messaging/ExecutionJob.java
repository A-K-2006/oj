package com.onlinejudge.common.messaging;

import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.common.domain.Language;

public record ExecutionJob(
        UUID jobId,
        UUID submissionId,
        UUID userId,
        UUID problemId,
        UUID contestId,
        Language language,
        String code,
        UUID testSetId,
        String storagePrefix,
        int timeLimitMs,
        int memoryLimitKb,
        int priority,
        int attempt,
        String traceId,
        Instant enqueuedAt) {
}
