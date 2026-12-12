package com.onlinejudge.submission;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.InternalProblemMetadata;
import com.onlinejudge.common.domain.Language;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.messaging.ExecutionJob;
import com.onlinejudge.common.messaging.LeaderboardUpdate;
import com.onlinejudge.common.messaging.NotificationEvent;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.common.messaging.VerdictResult;
import com.onlinejudge.common.security.JwtService;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.submission.client.ContestClient;
import com.onlinejudge.submission.client.ProblemClient;
import com.onlinejudge.submission.domain.Submission;
import com.onlinejudge.submission.domain.SubmissionEvent;
import com.onlinejudge.submission.repo.OutboxRepository;
import com.onlinejudge.submission.repo.SubmissionEventRepository;
import com.onlinejudge.submission.repo.SubmissionRepository;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class SubmissionFlowIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Container
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3.13-management");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("spring.rabbitmq.host", rabbit::getHost);
        registry.add("spring.rabbitmq.port", rabbit::getAmqpPort);
        registry.add("spring.rabbitmq.username", rabbit::getAdminUsername);
        registry.add("spring.rabbitmq.password", rabbit::getAdminPassword);
        registry.add("judge.jwt.secret", () -> "integration-test-secret-0123456789abcdef");
        registry.add("judge.internal.secret", () -> "test-internal-secret");
        registry.add("judge.services.problem-url", () -> "http://localhost:1");
        registry.add("judge.services.contest-url", () -> "http://localhost:1");
    }

    @MockBean
    private ProblemClient problemClient;
    @MockBean
    private ContestClient contestClient;

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private RabbitTemplate rabbitTemplate;
    @Autowired
    private SubmissionRepository submissions;
    @Autowired
    private SubmissionEventRepository events;
    @Autowired
    private OutboxRepository outbox;
    @Autowired
    private com.onlinejudge.submission.service.VerdictService verdicts;

    @BeforeEach
    void isolate() {
        // httpclient5 auto-retries 503 responses even for POST, which would turn the
        // fail-closed 503 assertions into cooldown 429s on the invisible second attempt.
        rest.getRestTemplate().setRequestFactory(new HttpComponentsClientHttpRequestFactory(
                HttpClientBuilder.create().disableAutomaticRetries().build()));
        // jobs from earlier tests must not leak into this test's queue assertions
        drain(RabbitNames.EXECUTION_QUEUE);
        drain(RabbitNames.NOTIFICATIONS_QUEUE);
        drain(RabbitNames.LEADERBOARD_QUEUE);
    }

    private void drain(String queue) {
        while (rabbitTemplate.receive(queue, 300) != null) {
            // discard
        }
    }

    @Test
    void submitQueuesExecutionJobAndLogsPendingEvent() {
        UUID userId = UUID.randomUUID();
        UUID problemId = UUID.randomUUID();
        UUID testSetId = UUID.randomUUID();
        stubProblem(problemId, testSetId);

        ResponseEntity<JsonNode> response = submit(userId, "key-" + UUID.randomUUID(), problemId, null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        JsonNode data = response.getBody().get("data");
        assertThat(data.get("status").asText()).isEqualTo("PENDING");
        UUID submissionId = UUID.fromString(data.get("id").asText());
        assertThat(data.get("testSetId").asText()).isEqualTo(testSetId.toString());

        ExecutionJob job = receive(RabbitNames.EXECUTION_QUEUE, new ParameterizedTypeReference<ExecutionJob>() {
        });
        assertThat(job).isNotNull();
        assertThat(job.jobId()).isEqualTo(submissionId);
        assertThat(job.submissionId()).isEqualTo(submissionId);
        assertThat(job.userId()).isEqualTo(userId);
        assertThat(job.testSetId()).isEqualTo(testSetId);
        assertThat(job.storagePrefix()).isEqualTo("problems/" + problemId + "/v1");
        assertThat(job.priority()).isZero();
        assertThat(job.code()).isEqualTo("print(1)");

        await(() -> outbox.findByPublishedAtIsNull().isEmpty());
        List<SubmissionEvent> log = events.findBySubmissionIdOrderBySeq(submissionId);
        assertThat(log).hasSize(1);
        assertThat(log.get(0).getSeq()).isEqualTo(1);
        assertThat(log.get(0).getStatus()).isEqualTo(SubmissionStatus.PENDING);
    }

    @Test
    void duplicateIdempotencyKeyReturnsOriginalWithoutNewJob() {
        UUID userId = UUID.randomUUID();
        UUID problemId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        String key = "dup-" + UUID.randomUUID();

        ResponseEntity<JsonNode> first = submit(userId, key, problemId, null);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        String firstId = first.getBody().get("data").get("id").asText();
        receive(RabbitNames.EXECUTION_QUEUE, new ParameterizedTypeReference<ExecutionJob>() {
        });

        ResponseEntity<JsonNode> second = submit(userId, key, problemId, null);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody().get("data").get("id").asText()).isEqualTo(firstId);
        ExecutionJob extra = rabbitTemplate.receiveAndConvert(RabbitNames.EXECUTION_QUEUE, 500,
                new ParameterizedTypeReference<ExecutionJob>() {
                });
        assertThat(extra).isNull();
    }

    @Test
    void missingIdempotencyKeyIs400() {
        UUID problemId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        HttpHeaders headers = auth(UUID.randomUUID(), Role.USER);
        ResponseEntity<JsonNode> response = rest.exchange("/api/submissions", HttpMethod.POST,
                new HttpEntity<>(Map.of("problemId", problemId, "language", "PYTHON3", "code", "x"), headers),
                JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void problemServiceFailureIs503AndUnknownProblemIs404() {
        UUID problemId = UUID.randomUUID();
        doThrow(new RuntimeException("connection refused")).when(problemClient).problem(any());
        assertThat(submit(UUID.randomUUID(), "k-" + UUID.randomUUID(), problemId, null).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        doReturn(ApiResponse.ok(null)).when(problemClient).problem(any());
        assertThat(submit(UUID.randomUUID(), "k-" + UUID.randomUUID(), problemId, null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void contestSubmissionFailsClosedWithoutContestService() {
        UUID problemId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        UUID contestId = UUID.randomUUID();
        doThrow(new RuntimeException("contest-service absent")).when(contestClient).window(any(), any());
        assertThat(submit(UUID.randomUUID(), "k-" + UUID.randomUUID(), problemId, contestId).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        doReturn(ApiResponse.ok(new ContestClient.ContestWindow(false))).when(contestClient).window(any(), any());
        assertThat(submit(UUID.randomUUID(), "k-" + UUID.randomUUID(), problemId, contestId).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void rapidSecondSubmissionIs429() {
        UUID userId = UUID.randomUUID();
        UUID problemId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        assertThat(submit(userId, "a-" + UUID.randomUUID(), problemId, null).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        assertThat(submit(userId, "b-" + UUID.randomUUID(), problemId, null).getStatusCode())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void verdictFlowUpdatesStatusEventsAndNotification() {
        UUID userId = UUID.randomUUID();
        UUID problemId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        UUID submissionId = UUID.fromString(submit(userId, "k-" + UUID.randomUUID(), problemId, null)
                .getBody().get("data").get("id").asText());
        receive(RabbitNames.EXECUTION_QUEUE, new ParameterizedTypeReference<ExecutionJob>() {
        });

        rabbitTemplate.convertAndSend(RabbitNames.RESULTS_EXCHANGE, RabbitNames.RK_VERDICT_PRACTICE,
                verdict(submissionId, SubmissionStatus.RUNNING, null, null));
        await(() -> statusOf(submissionId) == SubmissionStatus.RUNNING);

        rabbitTemplate.convertAndSend(RabbitNames.RESULTS_EXCHANGE, RabbitNames.RK_VERDICT_PRACTICE,
                verdict(submissionId, SubmissionStatus.AC, 42, 4096));
        await(() -> statusOf(submissionId) == SubmissionStatus.AC);
        Submission submission = submissions.findById(submissionId).orElseThrow();
        assertThat(submission.getExecutionTimeMs()).isEqualTo(42);
        assertThat(submission.getMemoryUsedKb()).isEqualTo(4096);

        List<SubmissionEvent> log = events.findBySubmissionIdOrderBySeq(submissionId);
        assertThat(log).hasSize(3);
        assertThat(log).extracting(SubmissionEvent::getSeq).containsExactly(1, 2, 3);
        assertThat(log).extracting(SubmissionEvent::getStatus)
                .containsExactly(SubmissionStatus.PENDING, SubmissionStatus.RUNNING, SubmissionStatus.AC);

        NotificationEvent statusUpdate = receive(RabbitNames.NOTIFICATIONS_QUEUE,
                new ParameterizedTypeReference<NotificationEvent>() {
                });
        assertThat(statusUpdate.type()).isEqualTo("STATUS_UPDATE");
        assertThat(statusUpdate.userId()).isEqualTo(userId);
        assertThat(statusUpdate.payload().get("status")).isEqualTo("RUNNING");
        assertThat(statusUpdate.payload().get("seq")).isEqualTo(2);

        NotificationEvent notification = receive(RabbitNames.NOTIFICATIONS_QUEUE,
                new ParameterizedTypeReference<NotificationEvent>() {
                });
        assertThat(notification).isNotNull();
        assertThat(notification.type()).isEqualTo("VERDICT_READY");
        assertThat(notification.userId()).isEqualTo(userId);
        assertThat(notification.payload().get("status")).isEqualTo("AC");
        assertThat(notification.payload().get("seq")).isEqualTo(3);
        assertThat(notification.payload().get("executionTimeMs")).isEqualTo(42);

        // duplicate final verdict: at-least-once redelivery must be a no-op
        rabbitTemplate.convertAndSend(RabbitNames.RESULTS_EXCHANGE, RabbitNames.RK_VERDICT_PRACTICE,
                verdict(submissionId, SubmissionStatus.AC, 42, 4096));
        await(() -> statusOf(submissionId) == SubmissionStatus.AC);
        assertThat(events.findBySubmissionIdOrderBySeq(submissionId)).hasSize(3);
    }

    @Test
    void contestVerdictEmitsLeaderboardUpdateWithPriorityJob() {
        UUID userId = UUID.randomUUID();
        UUID problemId = UUID.randomUUID();
        UUID contestId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        when(contestClient.window(any(), any())).thenReturn(ApiResponse.ok(new ContestClient.ContestWindow(true)));

        UUID submissionId = UUID.fromString(submit(userId, "k-" + UUID.randomUUID(), problemId, contestId)
                .getBody().get("data").get("id").asText());
        ExecutionJob job = receive(RabbitNames.EXECUTION_QUEUE, new ParameterizedTypeReference<ExecutionJob>() {
        });
        assertThat(job.priority()).isEqualTo(10);
        assertThat(job.contestId()).isEqualTo(contestId);

        rabbitTemplate.convertAndSend(RabbitNames.RESULTS_EXCHANGE, RabbitNames.RK_VERDICT_CONTEST,
                verdict(submissionId, SubmissionStatus.WA, 10, 1024));
        await(() -> statusOf(submissionId) == SubmissionStatus.WA);

        LeaderboardUpdate update = receive(RabbitNames.LEADERBOARD_QUEUE,
                new ParameterizedTypeReference<LeaderboardUpdate>() {
                });
        assertThat(update).isNotNull();
        assertThat(update.contestId()).isEqualTo(contestId);
        assertThat(update.userId()).isEqualTo(userId);
        assertThat(update.accepted()).isFalse();
        assertThat(update.attemptNumber()).isEqualTo(1);
    }

    @Test
    void accessControlOwnerOrAdminAndListFiltering() {
        UUID owner = UUID.randomUUID();
        UUID stranger = UUID.randomUUID();
        UUID problemId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        String id = submit(owner, "k-" + UUID.randomUUID(), problemId, null).getBody().get("data").get("id").asText();

        assertThat(get("/api/submissions/" + id, auth(owner, Role.USER)).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("/api/submissions/" + id, auth(stranger, Role.USER)).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("/api/submissions/" + id, auth(UUID.randomUUID(), Role.ADMIN)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(get("/api/submissions/" + id, new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        JsonNode ownerList = get("/api/submissions?problemId=" + problemId, auth(owner, Role.USER))
                .getBody().get("data");
        assertThat(ownerList.get("totalElements").asInt()).isEqualTo(1);
        JsonNode strangerList = get("/api/submissions", auth(stranger, Role.USER)).getBody().get("data");
        assertThat(strangerList.get("totalElements").asInt()).isZero();
        JsonNode adminList = get("/api/submissions?userId=" + owner, auth(UUID.randomUUID(), Role.ADMIN))
                .getBody().get("data");
        assertThat(adminList.get("totalElements").asInt()).isEqualTo(1);
    }

    @Test
    void rejectedSubmissionEmitsVerdictReady() {
        UUID userId = UUID.randomUUID();
        UUID problemId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        UUID submissionId = UUID.fromString(submit(userId, "k-" + UUID.randomUUID(), problemId, null)
                .getBody().get("data").get("id").asText());
        receive(RabbitNames.EXECUTION_QUEUE, new ParameterizedTypeReference<ExecutionJob>() {
        });

        verdicts.markRejected(submissionId, "queue full");
        await(() -> statusOf(submissionId) == SubmissionStatus.REJECTED);
        NotificationEvent notification = receive(RabbitNames.NOTIFICATIONS_QUEUE,
                new ParameterizedTypeReference<NotificationEvent>() {
                });
        assertThat(notification.type()).isEqualTo("VERDICT_READY");
        assertThat(notification.payload().get("status")).isEqualTo("REJECTED");
        assertThat(notification.payload().get("seq")).isEqualTo(2);
        assertThat(notification.payload().get("errorMessage")).isEqualTo("queue full");
    }

    @Test
    void internalEventsEndpointReturnsReplayLog() {
        UUID userId = UUID.randomUUID();
        UUID problemId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        UUID submissionId = UUID.fromString(submit(userId, "k-" + UUID.randomUUID(), problemId, null)
                .getBody().get("data").get("id").asText());
        receive(RabbitNames.EXECUTION_QUEUE, new ParameterizedTypeReference<ExecutionJob>() {
        });
        rabbitTemplate.convertAndSend(RabbitNames.RESULTS_EXCHANGE, RabbitNames.RK_VERDICT_PRACTICE,
                verdict(submissionId, SubmissionStatus.RUNNING, null, null));
        rabbitTemplate.convertAndSend(RabbitNames.RESULTS_EXCHANGE, RabbitNames.RK_VERDICT_PRACTICE,
                verdict(submissionId, SubmissionStatus.AC, 42, 4096));
        await(() -> statusOf(submissionId) == SubmissionStatus.AC);

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Secret", "test-internal-secret");
        ResponseEntity<JsonNode> response = rest.exchange("/internal/submissions/" + submissionId + "/events",
                HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = response.getBody().get("data");
        assertThat(data.get("userId").asText()).isEqualTo(userId.toString());
        assertThat(data.get("status").asText()).isEqualTo("AC");
        JsonNode events = data.get("events");
        assertThat(events).hasSize(3);
        assertThat(events.get(0).get("seq").asInt()).isEqualTo(1);
        assertThat(events.get(0).get("status").asText()).isEqualTo("PENDING");
        assertThat(events.get(2).get("status").asText()).isEqualTo("AC");
        assertThat(events.get(2).get("detail").get("executionTimeMs").asInt()).isEqualTo(42);
    }

    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meters;

    @Test
    void submitCountsAcceptedAndDuplicateOutcomes() {
        UUID userId = UUID.randomUUID();
        UUID problemId = UUID.randomUUID();
        stubProblem(problemId, UUID.randomUUID());
        String key = "metrics-" + UUID.randomUUID();
        double acceptedBefore = meters.counter("judge.submissions", "outcome", "accepted").count();
        double duplicateBefore = meters.counter("judge.submissions", "outcome", "duplicate").count();

        assertThat(submit(userId, key, problemId, null).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        submit(userId, key, problemId, null);

        assertThat(meters.counter("judge.submissions", "outcome", "accepted").count()).isEqualTo(acceptedBefore + 1);
        assertThat(meters.counter("judge.submissions", "outcome", "duplicate").count()).isEqualTo(duplicateBefore + 1);
    }

    private void stubProblem(UUID problemId, UUID testSetId) {
        when(problemClient.problem(problemId)).thenReturn(ApiResponse.ok(new InternalProblemMetadata(
                problemId, 1000, 65536, "EXACT", testSetId, "problems/" + problemId + "/v1", 2, true)));
    }

    private ResponseEntity<JsonNode> submit(UUID userId, String key, UUID problemId, UUID contestId) {
        HttpHeaders headers = auth(userId, Role.USER);
        headers.set("Idempotency-Key", key);
        Map<String, Object> body = contestId == null
                ? Map.of("problemId", problemId, "language", "PYTHON3", "code", "print(1)")
                : Map.of("problemId", problemId, "language", "PYTHON3", "code", "print(1)", "contestId", contestId);
        return rest.exchange("/api/submissions", HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path, HttpHeaders headers) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    private HttpHeaders auth(UUID userId, Role role) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtService.issueAccessToken(userId, role));
        return headers;
    }

    private VerdictResult verdict(UUID submissionId, SubmissionStatus status, Integer timeMs, Integer memKb) {
        return new VerdictResult(submissionId, submissionId, status, timeMs, memKb, null, null,
                List.of(), "test-worker", 1, "trace-test", Instant.now());
    }

    private SubmissionStatus statusOf(UUID submissionId) {
        return submissions.findById(submissionId).map(Submission::getStatus).orElse(null);
    }

    private <T> T receive(String queue, ParameterizedTypeReference<T> type) {
        T message = rabbitTemplate.receiveAndConvert(queue, 10_000, type);
        assertThat(message).as("message from " + queue).isNotNull();
        return message;
    }

    private static void await(Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (Boolean.TRUE.equals(condition.get())) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("condition not met within 10s");
    }
}
