package com.onlinejudge.leaderboard.repo;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.leaderboard.domain.Standing;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface StandingRepository extends JpaRepository<Standing, Standing.StandingId> {

    @Modifying
    @Query(value = "INSERT INTO standings (contest_id, user_id, solved, penalty_minutes, per_problem, updated_at) "
            + "VALUES (:contestId, :userId, 0, 0, '{}'::jsonb, now()) ON CONFLICT DO NOTHING", nativeQuery = true)
    void insertStub(@Param("contestId") UUID contestId, @Param("userId") UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Standing s where s.contestId = :contestId and s.userId = :userId")
    Optional<Standing> findForUpdate(@Param("contestId") UUID contestId, @Param("userId") UUID userId);

    List<Standing> findByContestId(UUID contestId);

    Page<Standing> findByContestId(UUID contestId, Pageable pageable);
}
