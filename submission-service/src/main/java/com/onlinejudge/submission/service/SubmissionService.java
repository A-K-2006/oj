package com.onlinejudge.submission.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.InternalProblemMetadata;
import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.exception.BadRequestException;
import com.onlinejudge.common.exception.ConflictException;
import com.onlinejudge.common.exception.ForbiddenException;
import com.onlinejudge.common.exception.NotFoundException;
import com.onlinejudge.common.exception.ServiceUnavailableException;
import com.onlinejudge.common.messaging.ExecutionJob;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.submission.api.dto.PageResponse;
import com.onlinejudge.submission.api.dto.SubmitRequest;
import com.onlinejudge.submission.api.dto.SubmissionResponse;
import com.onlinejudge.submission.api.dto.SubmissionSummaryResponse;
import com.onlinejudge.submission.client.ContestClient;
import com.onlinejudge.submission.client.ProblemClient;
import com.onlinejudge.submission.domain.Submission;
import com.onlinejudge.submission.repo.SubmissionRepository;
import feign.FeignException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.MDC;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SubmissionService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SubmissionService.class);

    private final SubmissionRepository submissions;
    private final ProblemClient problemClient;
    private final ContestClient contestClient;
    private final SubmitCooldown cooldown;
    private final EventLog events;
    private final OutboxWriter outbox;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;

    public SubmissionService(SubmissionRepository submissions, ProblemClient problemClient,
                             ContestClient contestClient, SubmitCooldown cooldown,
                             EventLog events, OutboxWriter outbox, TransactionTemplate tx,
                             MeterRegistry meters) {
        this.submissions = submissions;
        this.problemClient = problemClient;
        this.contestClient = contestClient;
        this.cooldown = cooldown;
        this.events = events;
        this.outbox = outbox;
        this.tx = tx;
        this.meters = meters;
    }

    public record SubmitOutcome(Submission submission, boolean duplicate) {
    }

    public SubmitOutcome submit(UUID userId, Role role, String idempotencyKey, SubmitRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new BadRequestException("Idempotency-Key header required (1-128 chars)");
        }
        // Dedup before cooldown: a client retrying the same request must get the original,
        // not a 429.
        Optional<Submission> existing = submissions.findByUserIdAndIdempotencyKey(userId, idempotencyKey);
        if (existing.isPresent()) {
            meters.counter("judge.submissions", "outcome", "duplicate").increment();
            return new SubmitOutcome(existing.get(), true);
        }
        cooldown.check(userId);

        // Feign calls run outside any DB transaction — no connection held during HTTP.
        InternalProblemMetadata problem = fetchProblem(request.problemId());
        if (!problem.published() && role != Role.ADMIN) {
            throw new NotFoundException("problem not found");
        }
        if (problem.activeTestSetId() == null) {
            throw new ConflictException("problem has no active test set");
        }
        if (request.contestId() != null) {
            checkContestWindow(request.contestId(), userId);
        }

        try {
            SubmitOutcome outcome = tx.execute(status -> {
                Submission submission = new Submission();
                submission.setUserId(userId);
                submission.setProblemId(request.problemId());
                submission.setContestId(request.contestId());
                submission.setLanguage(request.language());
                submission.setCode(request.code());
                submission.setStatus(SubmissionStatus.PENDING);
                submission.setIdempotencyKey(idempotencyKey);
                submission.setTestSetId(problem.activeTestSetId());
                submissions.saveAndFlush(submission);

                events.append(submission.getId(), SubmissionStatus.PENDING, Map.of());
                ExecutionJob job = new ExecutionJob(submission.getId(), submission.getId(), userId,
                        request.problemId(), request.contestId(), request.language(), request.code(),
                        problem.activeTestSetId(), problem.storagePrefix(), problem.timeLimitMs(),
                        problem.memoryLimitKb(), request.contestId() == null ? 0 : 10, 1,
                        MDC.get("traceId"), Instant.now());
                outbox.write(OutboxWriter.EXECUTION_JOB, RabbitNames.RK_EXECUTION_JOB, job);
                return new SubmitOutcome(submission, false);
            });
            meters.counter("judge.submissions", "outcome", "accepted").increment();
            log.info("submission {} accepted for user {}", outcome.submission().getId(), userId);
            return outcome;
        } catch (DataIntegrityViolationException race) {
            // concurrent submit with the same key won the unique constraint; our tx rolled
            // back cleanly, so read the winner in a fresh transaction
            Submission winner = submissions.findByUserIdAndIdempotencyKey(userId, idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("idempotency conflict without a winner"));
            meters.counter("judge.submissions", "outcome", "duplicate").increment();
            return new SubmitOutcome(winner, true);
        }
    }

    @Transactional(readOnly = true)
    public SubmissionResponse detail(UUID id, UUID userId, Role role) {
        Submission submission = submissions.findById(id)
                .orElseThrow(() -> new NotFoundException("submission not found"));
        if (!submission.getUserId().equals(userId) && role != Role.ADMIN) {
            throw new NotFoundException("submission not found");
        }
        return SubmissionResponse.from(submission);
    }

    @Transactional(readOnly = true)
    public PageResponse<SubmissionSummaryResponse> list(UUID callerId, Role role, UUID userIdFilter,
                                                        UUID problemId, UUID contestId, SubmissionStatus status,
                                                        int page, int size) {
        UUID owner = role == Role.ADMIN && userIdFilter != null ? userIdFilter : callerId;
        Specification<Submission> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("userId"), owner));
            if (problemId != null) {
                predicates.add(cb.equal(root.get("problemId"), problemId));
            }
            if (contestId != null) {
                predicates.add(cb.equal(root.get("contestId"), contestId));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        Page<Submission> result = submissions.findAll(spec,
                PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return PageResponse.from(result.map(SubmissionSummaryResponse::from));
    }

    private InternalProblemMetadata fetchProblem(UUID problemId) {
        ApiResponse<InternalProblemMetadata> response;
        try {
            response = problemClient.problem(problemId);
        } catch (FeignException.NotFound e) {
            throw new NotFoundException("problem not found");
        } catch (Exception e) {
            throw new ServiceUnavailableException("problem-service unavailable");
        }
        if (response == null || response.getData() == null) {
            throw new NotFoundException("problem not found");
        }
        return response.getData();
    }

    private void checkContestWindow(UUID contestId, UUID userId) {
        ApiResponse<ContestClient.ContestWindow> response;
        try {
            response = contestClient.window(contestId, userId);
        } catch (Exception e) {
            // fail-closed: no contest submission without a positive window check
            throw new ServiceUnavailableException("contest-service unavailable");
        }
        if (response == null || response.getData() == null || !response.getData().allowed()) {
            throw new ForbiddenException("contest window closed or not registered");
        }
    }
}
