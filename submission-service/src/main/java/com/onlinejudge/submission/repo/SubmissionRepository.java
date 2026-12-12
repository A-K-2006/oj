package com.onlinejudge.submission.repo;

import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.submission.domain.Submission;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

public interface SubmissionRepository extends JpaRepository<Submission, UUID>, JpaSpecificationExecutor<Submission> {

    Optional<Submission> findByUserIdAndIdempotencyKey(UUID userId, String idempotencyKey);

    long countByUserIdAndProblemIdAndContestId(UUID userId, UUID problemId, UUID contestId);
}
