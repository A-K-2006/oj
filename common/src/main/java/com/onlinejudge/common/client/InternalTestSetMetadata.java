package com.onlinejudge.common.client;

import java.util.List;
import java.util.UUID;

public record InternalTestSetMetadata(
        UUID id,
        UUID problemId,
        int version,
        String storagePrefix,
        String checksum,
        List<InternalTestCase> tests) {

    public record InternalTestCase(int ordinal, String inputKey, String outputKey,
                                   String inputSha256, String outputSha256, boolean sample) {
    }
}
