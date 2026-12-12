package com.onlinejudge.common.client;

import java.util.UUID;

public record InternalProblemMetadata(
        UUID id,
        int timeLimitMs,
        int memoryLimitKb,
        String comparisonMode,
        UUID activeTestSetId,
        String storagePrefix,
        int numTests,
        boolean published) {
}
