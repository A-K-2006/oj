package com.onlinejudge.common.messaging;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.onlinejudge.common.domain.SubmissionStatus;

public record VerdictResult(
        UUID jobId,
        UUID submissionId,
        SubmissionStatus status,
        Integer executionTimeMs,
        Integer memoryUsedKb,
        Integer failedTestIndex,
        String errorMessage,
        List<PerTest> perTest,
        String workerId,
        int attempt,
        String traceId,
        Instant finishedAt) {

    public record PerTest(int index, int timeMs, int memoryKb, String verdict) {
    }
}
