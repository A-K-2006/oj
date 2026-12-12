package com.onlinejudge.submission.service;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.onlinejudge.common.domain.SubmissionStatus;
import com.onlinejudge.common.messaging.LeaderboardUpdate;
import com.onlinejudge.common.messaging.NotificationEvent;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.common.messaging.VerdictResult;
import com.onlinejudge.submission.domain.Submission;
import com.onlinejudge.submission.repo.SubmissionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class VerdictService {

    private static final Logger log = LoggerFactory.getLogger(VerdictService.class);

    private final SubmissionRepository submissions;
    private final EventLog events;
    private final OutboxWriter outbox;

    public VerdictService(SubmissionRepository submissions, EventLog events, OutboxWriter outbox) {
        this.submissions = submissions;
        this.events = events;
        this.outbox = outbox;
    }

    @Transactional
    public void apply(VerdictResult verdict) {
        Submission submission = submissions.findById(verdict.submissionId()).orElse(null);
        if (submission == null) {
            log.warn("verdict for unknown submission {}, ignoring", verdict.submissionId());
            return;
        }
        SubmissionStatus next = verdict.status();
        if (!submission.getStatus().allowsTransitionTo(next)) {
            log.info("ignoring transition {} -> {} for submission {} (duplicate or out-of-order)",
                    submission.getStatus(), next, submission.getId());
            return;
        }
        submission.setStatus(next);
        Map<String, Object> detail = new HashMap<>();
        if (next.isFinal()) {
            submission.setExecutionTimeMs(verdict.executionTimeMs());
            submission.setMemoryUsedKb(verdict.memoryUsedKb());
            submission.setErrorMessage(verdict.errorMessage());
            detail.put("executionTimeMs", verdict.executionTimeMs());
            detail.put("memoryUsedKb", verdict.memoryUsedKb());
            detail.put("failedTestIndex", verdict.failedTestIndex());
            detail.put("errorMessage", verdict.errorMessage());
        }
        detail.put("workerId", verdict.workerId());
        detail.put("attempt", verdict.attempt());
        int seq = events.append(submission.getId(), next, detail);
        log.info("verdict {} applied to submission {} (seq {})", next, submission.getId(), seq);

        if (next == SubmissionStatus.RUNNING) {
            publishStatusUpdate(submission, verdict, seq);
        }
        if (next.isFinal()) {
            publishFinalEvents(submission, verdict, seq);
        }
    }

    @Transactional
    public void markRejected(UUID submissionId, String reason) {
        Submission submission = submissions.findById(submissionId).orElse(null);
        if (submission == null || submission.getStatus() != SubmissionStatus.PENDING) {
            return;
        }
        submission.setStatus(SubmissionStatus.REJECTED);
        submission.setErrorMessage(reason);
        int seq = events.append(submissionId, SubmissionStatus.REJECTED, Map.of("errorMessage", reason));
        Map<String, Object> payload = new HashMap<>();
        payload.put("submissionId", submissionId);
        payload.put("problemId", submission.getProblemId());
        payload.put("status", SubmissionStatus.REJECTED.name());
        payload.put("seq", seq);
        payload.put("errorMessage", reason);
        outbox.write(OutboxWriter.NOTIFICATION, RabbitNames.RK_NOTIFICATION,
                new NotificationEvent(UUID.randomUUID(), submission.getUserId(), "VERDICT_READY",
                        payload, Instant.now(), MDC.get("traceId")));
    }

    private void publishStatusUpdate(Submission submission, VerdictResult verdict, int seq) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("submissionId", submission.getId());
        payload.put("problemId", submission.getProblemId());
        payload.put("status", submission.getStatus().name());
        payload.put("seq", seq);
        outbox.write(OutboxWriter.NOTIFICATION, RabbitNames.RK_NOTIFICATION,
                new NotificationEvent(UUID.randomUUID(), submission.getUserId(), "STATUS_UPDATE",
                        payload, Instant.now(), verdict.traceId()));
    }

    private void publishFinalEvents(Submission submission, VerdictResult verdict, int seq) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("submissionId", submission.getId());
        payload.put("problemId", submission.getProblemId());
        payload.put("status", submission.getStatus().name());
        payload.put("seq", seq);
        payload.put("executionTimeMs", submission.getExecutionTimeMs());
        payload.put("memoryUsedKb", submission.getMemoryUsedKb());
        payload.put("errorMessage", submission.getErrorMessage());
        NotificationEvent notification = new NotificationEvent(UUID.randomUUID(), submission.getUserId(),
                "VERDICT_READY", payload, Instant.now(), verdict.traceId());
        outbox.write(OutboxWriter.NOTIFICATION, RabbitNames.RK_NOTIFICATION, notification);

        if (submission.getContestId() != null) {
            long attempts = submissions.countByUserIdAndProblemIdAndContestId(
                    submission.getUserId(), submission.getProblemId(), submission.getContestId());
            LeaderboardUpdate update = new LeaderboardUpdate(UUID.randomUUID(), submission.getContestId(),
                    submission.getUserId(), submission.getProblemId(),
                    submission.getStatus() == SubmissionStatus.AC, (int) attempts,
                    submission.getCreatedAt(), verdict.traceId(), submission.getStatus().name());
            outbox.write(OutboxWriter.LEADERBOARD_UPDATE, RabbitNames.RK_LEADERBOARD_UPDATE, update);
        }
    }
}
