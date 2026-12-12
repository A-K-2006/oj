package com.onlinejudge.worker.service;

import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.worker.sandbox.SandboxRunner;
import com.onlinejudge.worker.sandbox.SandboxRunner.RunResult;

public final class VerdictMapper {

    private VerdictMapper() {
    }

    public static SubmissionStatus mapRun(RunResult result, byte[] expected, String comparisonMode,
                                          long outputCapBytes) {
        if (result.timedOut()) {
            return SubmissionStatus.TLE;
        }
        if (result.oomKilled()) {
            return SubmissionStatus.MLE;
        }
        if (SandboxRunner.isOutputFlood(result, outputCapBytes)) {
            return SubmissionStatus.PE;
        }
        if (result.exitCode() != 0) {
            return SubmissionStatus.RE;
        }
        return OutputComparator.matches(result.output(), expected, comparisonMode)
                ? SubmissionStatus.AC
                : SubmissionStatus.WA;
    }
}
