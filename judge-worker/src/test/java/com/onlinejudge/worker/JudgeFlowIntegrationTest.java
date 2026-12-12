package com.onlinejudge.worker;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.github.dockerjava.api.DockerClient;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.InternalProblemMetadata;
import com.onlinejudge.common.client.InternalTestSetMetadata;
import com.onlinejudge.common.client.InternalTestSetMetadata.InternalTestCase;
import com.onlinejudge.common.client.SubmissionStatusResponse;
import com.onlinejudge.common.domain.Language;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.messaging.ExecutionJob;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.common.messaging.VerdictResult;
import com.onlinejudge.common.security.TokenUtils;
import com.onlinejudge.worker.client.ProblemClient;
import com.onlinejudge.worker.client.SubmissionClient;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Runs against the REAL host Docker daemon: the worker spawns actual sandbox sibling
 * containers, so the abuse suite proves containment, not simulation.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "judge.sandbox.seccomp-path=../docker/seccomp-judge.json")
@Testcontainers
class JudgeFlowIntegrationTest {

    @Container
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3.13-management");

    @Container
    static GenericContainer<?> minio = new GenericContainer<>("bitnamilegacy/minio:2025.7.23-debian-12-r5")
            .withExposedPorts(9000)
            .withEnv("MINIO_ROOT_USER", "judgeadmin")
            .withEnv("MINIO_ROOT_PASSWORD", "judgeadmin")
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofSeconds(90)));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", rabbit::getHost);
        registry.add("spring.rabbitmq.port", rabbit::getAmqpPort);
        registry.add("spring.rabbitmq.username", rabbit::getAdminUsername);
        registry.add("spring.rabbitmq.password", rabbit::getAdminPassword);
        registry.add("judge.minio.endpoint", () -> "http://" + minio.getHost() + ":" + minio.getMappedPort(9000));
        registry.add("judge.services.problem-url", () -> "http://localhost:1");
        registry.add("judge.services.submission-url", () -> "http://localhost:1");
        registry.add("judge.internal.secret", () -> "test-internal-secret");
    }

    @TestConfiguration
    static class ResultQueues {
        // Named, non-exclusive, non-auto-delete: exclusive AnonymousQueues are bound to
        // the declaring connection and NOT_FOUND on receive from another connection.
        @Bean
        Queue allResults() {
            return new Queue("test-all-results", false, false, false);
        }

        @Bean
        Queue contestResults() {
            return new Queue("test-contest-results", false, false, false);
        }

        @Bean
        Binding allResultsBinding(Queue allResults, TopicExchange resultsExchange) {
            return BindingBuilder.bind(allResults).to(resultsExchange).with(RabbitNames.RK_VERDICT_PATTERN);
        }

        @Bean
        Binding contestResultsBinding(Queue contestResults, TopicExchange resultsExchange) {
            return BindingBuilder.bind(contestResults).to(resultsExchange).with(RabbitNames.RK_VERDICT_CONTEST);
        }
    }

    @MockBean
    private ProblemClient problemClient;
    @MockBean
    private SubmissionClient submissionClient;

    @Autowired
    private RabbitTemplate rabbitTemplate;
    @Autowired
    private MinioClient minioClient;
    @Autowired
    private DockerClient dockerClient;
    @Autowired
    private Queue allResults;
    @Autowired
    private Queue contestResults;

    @BeforeEach
    void stubs() throws Exception {
        if (!minioClient.bucketExists(BucketExistsArgs.builder().bucket("judge-tests").build())) {
            minioClient.makeBucket(MakeBucketArgs.builder().bucket("judge-tests").build());
        }
        when(submissionClient.status(any()))
                .thenReturn(ApiResponse.ok(new SubmissionStatusResponse(UUID.randomUUID(), "PENDING")));
        // contest verdicts fan out to both test queues; drain leftovers from earlier tests
        while (rabbitTemplate.receive(allResults.getName(), 200) != null) {
            // discard
        }
        while (rabbitTemplate.receive(contestResults.getName(), 200) != null) {
            // discard
        }
    }

    private static final String PYTHON_AC = "a,b=map(int,input().split())\nprint(a+b)\n";

    @Test
    void pythonCorrectAnswerProducesAcWithMetrics() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, PYTHON_AC);
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.AC);
        assertThat(verdict.perTest()).hasSize(1);
        assertThat(verdict.perTest().get(0).verdict()).isEqualTo("AC");
        assertThat(verdict.executionTimeMs()).isGreaterThanOrEqualTo(0);
        assertThat(verdict.memoryUsedKb()).isGreaterThan(0);
        assertThat(verdict.workerId()).startsWith("worker-");
        assertThat(verdict.failedTestIndex()).isNull();
    }

    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meters;

    @Test
    void judgeExecutionTimerRecordsLanguageAndVerdict() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, PYTHON_AC);
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.AC);
        io.micrometer.core.instrument.Timer timer = meters.find("judge.execution")
                .tag("language", "PYTHON3").tag("verdict", "AC").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isPositive();
        assertThat(timer.totalTime(java.util.concurrent.TimeUnit.SECONDS)).isGreaterThan(0);
    }

    @Test
    void wrongAnswerReportsFailedTestIndex() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, "a,b=map(int,input().split())\nprint(a-b)\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.WA);
        assertThat(verdict.failedTestIndex()).isEqualTo(1);
    }

    @Test
    void infiniteLoopIsTle() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 500, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, "while True:\n    pass\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.TLE);
    }

    @Test
    void memoryHogIsMle() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 5000, 32768,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, "x = bytearray(256*1024*1024)\nprint(len(x))\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.MLE);
    }

    @Test
    void nonzeroExitIsRe() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, "import sys\nsys.exit(3)\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.RE);
    }

    @Test
    void syntaxErrorIsCe() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, "def broken(\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.CE);
        assertThat(verdict.errorMessage()).isNotBlank();
    }

    @Test
    void outputFloodIsPe() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 5000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, "import sys\nwhile True:\n    sys.stdout.write('x'*65536)\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.PE);
    }

    @Test
    void cppCompilesAndRuns() {
        Fixture f = fixture(Language.CPP17, "EXACT", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f,
                "#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<std::endl;}\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.AC);
    }

    @Test
    void javaCompilesAndRunsWithMultipliers() {
        Fixture f = fixture(Language.JAVA17, "EXACT", 1000, 131072,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f,
                "public class Main{public static void main(String[] a){"
                        + "java.util.Scanner s=new java.util.Scanner(System.in);"
                        + "System.out.println(s.nextInt()+s.nextInt());}}\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.AC);
    }

    @Test
    void multiTestStopsAtFirstFailure() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 2000, 262144,
                new String[][]{{"a\n", "a\n"}, {"b\n", "DELIBERATELY WRONG\n"}, {"c\n", "c\n"}});
        VerdictResult verdict = judge(f, "print(input())\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.WA);
        assertThat(verdict.failedTestIndex()).isEqualTo(2);
        assertThat(verdict.perTest()).hasSize(2);
    }

    @Test
    void tokenModeIgnoresWhitespaceLayout() {
        Fixture f = fixture(Language.PYTHON3, "TOKEN", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, "print('  3  ')\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.AC);
    }

    @Test
    void forkBombIsContainedByPidsLimit() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 3000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, "import os\nwhile True:\n    os.fork()\n");
        assertThat(verdict.status()).isIn(SubmissionStatus.RE, SubmissionStatus.TLE);
        assertNoSandboxContainersLeft();
    }

    @Test
    void networkExfiltrationFails() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 5000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f,
                "import urllib.request\nurllib.request.urlopen('http://example.com', timeout=2)\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.RE);
    }

    @Test
    void hostDockerSocketIsNotReachableFromSandbox() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        VerdictResult verdict = judge(f, "print(open('/var/run/docker.sock').read())\n");
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.RE);
    }

    @Test
    void checksumMismatchRetriesThenSystemErrorAndDlq() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        InternalTestCase bad = new InternalTestCase(1, f.tests.get(0).inputKey(), f.tests.get(0).outputKey(),
                "0".repeat(64), f.tests.get(0).outputSha256(), false);
        when(problemClient.testSet(f.testSetId)).thenReturn(ApiResponse.ok(new InternalTestSetMetadata(
                f.testSetId, f.problemId, 1, "problems/" + f.problemId + "/v1", "checksum", List.of(bad))));

        publish(f, PYTHON_AC, null);
        VerdictResult verdict = awaitFinal(allResults.getName(), 30_000);
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.SYSTEM_ERROR);
        assertThat(verdict.errorMessage()).contains("checksum");
        ExecutionJob parked = rabbitTemplate.receiveAndConvert(RabbitNames.EXECUTION_DLQ, 10_000,
                new ParameterizedTypeReference<ExecutionJob>() {
                });
        assertThat(parked).isNotNull();
        assertThat(parked.attempt()).isEqualTo(3);
    }

    @Test
    void contestJobPublishesOnContestRoutingKey() {
        Fixture f = fixture(Language.PYTHON3, "EXACT", 2000, 262144,
                new String[][]{{"1 2\n", "3\n"}});
        UUID contestId = UUID.randomUUID();
        publish(f, PYTHON_AC, contestId);
        VerdictResult verdict = awaitFinal(contestResults.getName(), 20_000);
        assertThat(verdict.status()).isEqualTo(SubmissionStatus.AC);
    }

    private record Fixture(UUID problemId, UUID testSetId, List<InternalTestCase> tests,
                           int timeLimitMs, int memoryLimitKb, String comparisonMode, Language language) {
    }

    private Fixture fixture(Language language, String mode, int timeLimitMs, int memoryLimitKb,
                            String[][] inputExpected) {
        UUID problemId = UUID.randomUUID();
        UUID testSetId = UUID.randomUUID();
        String prefix = "problems/" + problemId + "/v1";
        List<InternalTestCase> tests = new ArrayList<>();
        try {
            for (int i = 0; i < inputExpected.length; i++) {
                byte[] in = inputExpected[i][0].getBytes(StandardCharsets.UTF_8);
                byte[] out = inputExpected[i][1].getBytes(StandardCharsets.UTF_8);
                String inKey = prefix + "/" + (i + 1) + ".in";
                String outKey = prefix + "/" + (i + 1) + ".out";
                put(inKey, in);
                put(outKey, out);
                tests.add(new InternalTestCase(i + 1, inKey, outKey,
                        TokenUtils.sha256Hex(in), TokenUtils.sha256Hex(out), false));
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        when(problemClient.problem(problemId)).thenReturn(ApiResponse.ok(new InternalProblemMetadata(
                problemId, timeLimitMs, memoryLimitKb, mode, testSetId, prefix, tests.size(), true)));
        when(problemClient.testSet(testSetId)).thenReturn(ApiResponse.ok(new InternalTestSetMetadata(
                testSetId, problemId, 1, prefix, "checksum", tests)));
        return new Fixture(problemId, testSetId, tests, timeLimitMs, memoryLimitKb, mode, language);
    }

    private void put(String key, byte[] bytes) throws Exception {
        minioClient.putObject(PutObjectArgs.builder().bucket("judge-tests").object(key)
                .stream(new ByteArrayInputStream(bytes), bytes.length, -1).build());
    }

    private VerdictResult judge(Fixture f, String code) {
        publish(f, code, null);
        return awaitFinal(allResults.getName(), 60_000);
    }

    private void publish(Fixture f, String code, UUID contestId) {
        ExecutionJob job = new ExecutionJob(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                f.problemId(), contestId, f.language(), code, f.testSetId(),
                "problems/" + f.problemId() + "/v1", f.timeLimitMs(), f.memoryLimitKb(),
                contestId == null ? 0 : 10, 1, "trace-test", Instant.now());
        rabbitTemplate.convertAndSend(RabbitNames.EXECUTION_EXCHANGE, RabbitNames.RK_EXECUTION_JOB, job);
    }

    private VerdictResult awaitFinal(String queue, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            VerdictResult result = rabbitTemplate.receiveAndConvert(queue, 2000,
                    new ParameterizedTypeReference<VerdictResult>() {
                    });
            if (result != null && result.status() != SubmissionStatus.RUNNING) {
                return result;
            }
        }
        throw new AssertionError("no final verdict within " + timeoutMs + "ms");
    }

    private void assertNoSandboxContainersLeft() {
        // docker's name filter is substring-based: it also matches the compose worker
        // (docker-judge-worker-1); sandbox containers are exactly the /judge-<jobId>-* ones
        assertThat(dockerClient.listContainersCmd().withNameFilter(List.of("judge-")).exec())
                .filteredOn(container -> container.getNames()[0].startsWith("/judge-"))
                .isEmpty();
    }
}
