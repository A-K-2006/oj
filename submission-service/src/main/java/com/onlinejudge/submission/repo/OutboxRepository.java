package com.onlinejudge.submission.repo;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.submission.domain.OutboxEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OutboxRepository extends JpaRepository<OutboxEntry, UUID> {

    @Query(value = "SELECT * FROM outbox WHERE published_at IS NULL ORDER BY created_at LIMIT :batch FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    List<OutboxEntry> claimBatch(@Param("batch") int batch);

    List<OutboxEntry> findByPublishedAtIsNull();
}
