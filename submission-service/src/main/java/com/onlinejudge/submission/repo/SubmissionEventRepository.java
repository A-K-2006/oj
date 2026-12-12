package com.onlinejudge.submission.repo;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.submission.domain.SubmissionEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SubmissionEventRepository extends JpaRepository<SubmissionEvent, UUID> {

    @Query("SELECT COALESCE(MAX(e.seq), 0) FROM SubmissionEvent e WHERE e.submissionId = :submissionId")
    int maxSeq(@Param("submissionId") UUID submissionId);

    List<SubmissionEvent> findBySubmissionIdOrderBySeq(UUID submissionId);
}
