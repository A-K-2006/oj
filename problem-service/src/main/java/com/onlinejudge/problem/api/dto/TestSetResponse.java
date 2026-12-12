package com.onlinejudge.problem.api.dto;

import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.problem.domain.TestSet;

public record TestSetResponse(UUID id, int version, int numTests, String checksum, boolean active, Instant createdAt) {

    public static TestSetResponse from(TestSet set) {
        return new TestSetResponse(set.getId(), set.getVersion(), set.getNumTests(), set.getChecksum(),
                set.isActive(), set.getCreatedAt());
    }
}
