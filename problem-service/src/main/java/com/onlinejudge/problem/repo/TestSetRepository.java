package com.onlinejudge.problem.repo;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.problem.domain.TestSet;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface TestSetRepository extends JpaRepository<TestSet, UUID> {

    Optional<TestSet> findTopByProblemIdOrderByVersionDesc(UUID problemId);

    Optional<TestSet> findByProblemIdAndActiveTrue(UUID problemId);

    List<TestSet> findByProblemIdOrderByVersionDesc(UUID problemId);

    @Transactional
    @Modifying
    @Query("UPDATE TestSet t SET t.active = false WHERE t.problemId = :problemId AND t.active = true")
    int deactivateAll(@Param("problemId") UUID problemId);
}
