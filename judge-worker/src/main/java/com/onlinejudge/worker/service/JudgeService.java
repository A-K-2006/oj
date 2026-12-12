package com.onlinejudge.worker.service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.InternalProblemMetadata;
import com.onlinejudge.common.client.InternalTestSetMetadata;
import com.onlinejudge.common.client.InternalTestSetMetadata.InternalTestCase;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.messaging.ExecutionJob;
import com.onlinejudge.common.messaging.VerdictResult;
import com.onlinejudge.common.messaging.VerdictResult.PerTest;
import com.onlinejudge.common.security.TokenUtils;
import com.onlinejudge.worker.client.ProblemClient;
import com.onlinejudge.worker.config.LanguageRegistry;
import com.onlinejudge.worker.config.LanguageRegistry.LanguageSpec;
import com.onlinejudge.worker.config.SandboxProperties;
import com.onlinejudge.worker.sandbox.SandboxRunner;
import com.onlinejudge.worker.sandbox.SandboxRunner.CompileResult;
import com.onlinejudge.worker.sandbox.SandboxRunner.RunResult;
import com.onlinejudge.worker.storage.TestSetStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class JudgeService {

    private static final Logger log = LoggerFactory.getLogger(JudgeService.class);

    private final ProblemClient problemClient;
    private final TestSetStorage storage;
    private final LanguageRegistry registry;
    private final SandboxRunner runner;
    private final SandboxProperties props;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    private final String workerId = "worker-" + UUID.randomUUID();

    public JudgeService(ProblemClient problemClient, TestSetStorage storage, LanguageRegistry registry,
                        SandboxRunner runner, SandboxProperties props,
                        io.micrometer.core.instrument.MeterRegistry meters) {
        this.problemClient = problemClient;
        this.storage = storage;
        this.registry = registry;
        this.runner = runner;
        this.props = props;
        this.meters = meters;
    }

    public VerdictResult judge(ExecutionJob job) {
        io.micrometer.core.instrument.Timer.Sample sample = io.micrometer.core.instrument.Timer.start(meters);
        VerdictResult result = doJudge(job);
        sample.stop(io.micrometer.core.instrument.Timer.builder("judge.execution")
                .publishPercentiles(0.5, 0.95, 0.99)
                .publishPercentileHistogram(true)
                .tag("language", job.language().name())
                .tag("verdict", result.status().name())
                .register(meters));
        return result;
    }

    private VerdictResult doJudge(ExecutionJob job) {
        LanguageSpec spec = registry.spec(job.language());
        InternalProblemMetadata problem = fetchProblem(job.problemId());
        InternalTestSetMetadata set = fetchTestSet(job.testSetId());
        if (!set.problemId().equals(job.problemId())) {
            throw new InfraException("test set " + set.id() + " belongs to a different problem");
        }
        List<InternalTestCase> tests = set.tests().stream()
                .sorted(Comparator.comparingInt(InternalTestCase::ordinal)).toList();
        if (tests.isEmpty()) {
            throw new InfraException("test set " + set.id() + " has no tests");
        }

        List<byte[][]> data = new ArrayList<>();
        for (InternalTestCase test : tests) {
            data.add(downloadVerified(test));
        }

        CompileResult compile = runner.compile(job.jobId().toString(), spec,
                job.code().getBytes(StandardCharsets.UTF_8));
        if (compile.timedOut() || compile.exitCode() != 0) {
            String message = compile.timedOut() ? "compile timed out" : tail(compile.logTail());
            return verdict(job, SubmissionStatus.CE, null, null, null, message, List.of());
        }

        long wallLimitMs = (long) (job.timeLimitMs() * spec.timeMultiplier()) + props.startupGraceMs();
        long memoryKb = (long) (job.memoryLimitKb() * spec.memoryMultiplier());
        List<PerTest> perTest = new ArrayList<>();
        SubmissionStatus status = SubmissionStatus.AC;
        Integer failedIndex = null;
        String errorMessage = null;
        long maxCpuMs = 0;
        long maxRssKb = 0;

        for (int i = 0; i < tests.size(); i++) {
            InternalTestCase test = tests.get(i);
            RunResult run = runner.run(job.jobId().toString(), test.ordinal(), spec,
                    compile.artifacts(), data.get(i)[0], memoryKb, wallLimitMs);
            SubmissionStatus verdict = VerdictMapper.mapRun(run, data.get(i)[1],
                    problem.comparisonMode(), props.outputCapBytes());
            perTest.add(new PerTest(test.ordinal(), (int) run.cpuTimeMs(), (int) run.peakRssKb(), verdict.name()));
            maxCpuMs = Math.max(maxCpuMs, run.cpuTimeMs());
            maxRssKb = Math.max(maxRssKb, run.peakRssKb());
            if (verdict != SubmissionStatus.AC) {
                status = verdict;
                failedIndex = test.ordinal();
                errorMessage = verdict == SubmissionStatus.RE ? tail(run.stderrTail()) : null;
                if (props.stopOnFirstFailure()) {
                    break;
                }
            }
        }
        return verdict(job, status, (int) maxCpuMs, (int) maxRssKb, failedIndex, errorMessage, perTest);
    }

    public String workerId() {
        return workerId;
    }

    private byte[][] downloadVerified(InternalTestCase test) {
        try {
            byte[] input = storage.get(test.inputKey());
            byte[] expected = storage.get(test.outputKey());
            if (!TokenUtils.sha256Hex(input).equals(test.inputSha256())
                    || !TokenUtils.sha256Hex(expected).equals(test.outputSha256())) {
                throw new InfraException("checksum mismatch for test " + test.ordinal()
                        + " of set (stored bytes differ from metadata)");
            }
            return new byte[][]{input, expected};
        } catch (InfraException e) {
            throw e;
        } catch (Exception e) {
            throw new InfraException("cannot fetch test " + test.ordinal() + " from object storage", e);
        }
    }

    private InternalProblemMetadata fetchProblem(UUID problemId) {
        try {
            ApiResponse<InternalProblemMetadata> response = problemClient.problem(problemId);
            if (response == null || response.getData() == null) {
                throw new InfraException("problem metadata missing for " + problemId);
            }
            return response.getData();
        } catch (InfraException e) {
            throw e;
        } catch (Exception e) {
            throw new InfraException("problem-service unreachable", e);
        }
    }

    private InternalTestSetMetadata fetchTestSet(UUID testSetId) {
        try {
            ApiResponse<InternalTestSetMetadata> response = problemClient.testSet(testSetId);
            if (response == null || response.getData() == null) {
                throw new InfraException("test set metadata missing for " + testSetId);
            }
            return response.getData();
        } catch (InfraException e) {
            throw e;
        } catch (Exception e) {
            throw new InfraException("problem-service unreachable", e);
        }
    }

    private VerdictResult verdict(ExecutionJob job, SubmissionStatus status, Integer timeMs, Integer memKb,
                                  Integer failedIndex, String errorMessage, List<PerTest> perTest) {
        return new VerdictResult(job.jobId(), job.submissionId(), status, timeMs, memKb, failedIndex,
                errorMessage, perTest, workerId, job.attempt(), job.traceId(), Instant.now());
    }

    private static String tail(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        return text.length() <= 2000 ? text : text.substring(text.length() - 2000);
    }
}
