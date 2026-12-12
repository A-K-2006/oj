package com.onlinejudge.notification.repo;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.notification.domain.Notification;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface NotificationRepository extends JpaRepository<Notification, UUID> {

    @Query("SELECT COALESCE(MAX(n.seq), 0) FROM Notification n WHERE n.userId = :userId")
    int maxSeq(@Param("userId") UUID userId);

    List<Notification> findByUserIdAndSeqGreaterThanOrderBySeq(UUID userId, int seq);

    Page<Notification> findByUserIdAndSeqGreaterThanOrderBySeq(UUID userId, int seq, Pageable pageable);

    Optional<Notification> findByIdAndUserId(UUID id, UUID userId);
}
