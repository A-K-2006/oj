package com.onlinejudge.submission;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.domain.Language;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.messaging.ExecutionJob;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.submission.domain.OutboxEntry;
import com.onlinejudge.submission.domain.Submission;
import com.onlinejudge.submission.domain.SubmissionEvent;
import com.onlinejudge.submission.repo.OutboxRepository;
import com.onlinejudge.submission.repo.SubmissionEventRepository;
import com.onlinejudge.submission.repo.SubmissionRepository;
import com.onlinejudge.submission.service.OutboxPoller;
import com.onlinejudge.submission.service.OutboxWriter;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exit-gate proof at test level: the poller is disabled, rows are written directly
 * (as if the process died right after the submit transaction committed, before any
 * publish), and a later pollOnce() must still deliver them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"judge.outbox.enabled=false", "judge.submissions.cooldown-seconds=0"})
@Testcontainers
class OutboxRecoveryIntegrationTest {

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

    @Autowired
    private OutboxPoller poller;
    @Autowired
    private RabbitTemplate rabbitTemplate;
    @Autowired
    private SubmissionRepository submissions;
    @Autowired
    private SubmissionEventRepository events;
    @Autowired
    private OutboxRepository outbox;
    @Autowired
    private ObjectMapper mapper;

    @Test
    void unpublishedRowFromCrashedProcessStillGetsQueued() throws Exception {
        Submission submission = pendingSubmission();
        UUID testSetId = UUID.randomUUID();
        ExecutionJob job = new ExecutionJob(submission.getId(), submission.getId(), submission.getUserId(),
                submission.getProblemId(), null, Language.PYTHON3, "print(1)", testSetId,
                "problems/" + submission.getProblemId() + "/v1", 1000, 65536, 0, 1, "trace-crash", Instant.now());
        OutboxEntry entry = outboxRow(OutboxWriter.EXECUTION_JOB, RabbitNames.RK_EXECUTION_JOB, job);
        assertThat(entry.getPublishedAt()).isNull();

        // the "crash" happened here: row committed, nothing published, poller was dead
        poller.pollOnce();

        ExecutionJob received = rabbitTemplate.receiveAndConvert(RabbitNames.EXECUTION_QUEUE, 10_000,
                new ParameterizedTypeReference<ExecutionJob>() {
                });
        assertThat(received).isNotNull();
        assertThat(received.submissionId()).isEqualTo(submission.getId());
        assertThat(received.testSetId()).isEqualTo(testSetId);
        assertThat(received.traceId()).isEqualTo("trace-crash");
        assertThat(outbox.findById(entry.getId()).orElseThrow().getPublishedAt()).isNotNull();
        assertThat(submissions.findById(submission.getId()).orElseThrow().getStatus())
                .isEqualTo(SubmissionStatus.PENDING);
    }

    @Test
    void unroutableJobMarksSubmissionRejected() throws Exception {
        Submission submission = pendingSubmission();
        ExecutionJob job = new ExecutionJob(submission.getId(), submission.getId(), submission.getUserId(),
                submission.getProblemId(), null, Language.CPP17, "int main(){}", UUID.randomUUID(),
                "problems/x/v1", 2000, 262144, 0, 1, "trace-reject", Instant.now());
        OutboxEntry entry = outboxRow(OutboxWriter.EXECUTION_JOB, "no.such.routing.key", job);

        poller.pollOnce();

        assertThat(outbox.findById(entry.getId()).orElseThrow().getPublishedAt()).isNotNull();
        Submission rejected = submissions.findById(submission.getId()).orElseThrow();
        assertThat(rejected.getStatus()).isEqualTo(SubmissionStatus.REJECTED);
        assertThat(rejected.getErrorMessage()).contains("publish rejected");
        assertThat(events.findBySubmissionIdOrderBySeq(submission.getId()))
                .extracting(SubmissionEvent::getStatus)
                .containsExactly(SubmissionStatus.PENDING, SubmissionStatus.REJECTED);
    }

    private Submission pendingSubmission() {
        Submission submission = new Submission();
        submission.setUserId(UUID.randomUUID());
        submission.setProblemId(UUID.randomUUID());
        submission.setLanguage(Language.PYTHON3);
        submission.setCode("print(1)");
        submission.setStatus(SubmissionStatus.PENDING);
        submission.setIdempotencyKey("k-" + UUID.randomUUID());
        submission.setTestSetId(UUID.randomUUID());
        submissions.saveAndFlush(submission);
        SubmissionEvent event = new SubmissionEvent();
        event.setSubmissionId(submission.getId());
        event.setSeq(1);
        event.setStatus(SubmissionStatus.PENDING);
        events.save(event);
        return submission;
    }

    private OutboxEntry outboxRow(String aggregateType, String routingKey, Object payload) throws Exception {
        OutboxEntry entry = new OutboxEntry();
        entry.setAggregateType(aggregateType);
        entry.setRoutingKey(routingKey);
        entry.setPayload(mapper.writeValueAsString(payload));
        return outbox.saveAndFlush(entry);
    }
}
