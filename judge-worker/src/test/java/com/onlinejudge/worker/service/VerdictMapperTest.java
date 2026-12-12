package com.onlinejudge.worker.service;

import java.nio.charset.StandardCharsets;

import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.worker.sandbox.SandboxRunner.RunResult;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class VerdictMapperTest {

    private static final byte[] EXPECTED = "3\n".getBytes(StandardCharsets.UTF_8);
    private static final long CAP = 1024;

    private static RunResult run(long exit, boolean oom, boolean timedOut, String output) {
        return new RunResult(exit, oom, timedOut, output.getBytes(StandardCharsets.UTF_8), "", 5, 1000, 10);
    }

    @Test
    void timeoutAndOomTakePrecedence() {
        assertThat(VerdictMapper.mapRun(run(137, true, true, ""), EXPECTED, "EXACT", CAP))
                .isEqualTo(SubmissionStatus.TLE);
        assertThat(VerdictMapper.mapRun(run(137, true, false, ""), EXPECTED, "EXACT", CAP))
                .isEqualTo(SubmissionStatus.MLE);
    }

    @Test
    void outputFloodIsPeViaSigxfszOrCap() {
        assertThat(VerdictMapper.mapRun(run(153, false, false, ""), EXPECTED, "EXACT", CAP))
                .isEqualTo(SubmissionStatus.PE);
        assertThat(VerdictMapper.mapRun(run(0, false, false, "x".repeat(1024)), EXPECTED, "EXACT", CAP))
                .isEqualTo(SubmissionStatus.PE);
    }

    @Test
    void nonzeroExitIsRe() {
        assertThat(VerdictMapper.mapRun(run(3, false, false, ""), EXPECTED, "EXACT", CAP))
                .isEqualTo(SubmissionStatus.RE);
    }

    @Test
    void cleanExitComparesOutput() {
        assertThat(VerdictMapper.mapRun(run(0, false, false, "3\n"), EXPECTED, "EXACT", CAP))
                .isEqualTo(SubmissionStatus.AC);
        assertThat(VerdictMapper.mapRun(run(0, false, false, "4\n"), EXPECTED, "EXACT", CAP))
                .isEqualTo(SubmissionStatus.WA);
    }
}
