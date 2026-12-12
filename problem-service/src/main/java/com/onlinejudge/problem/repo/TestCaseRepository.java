package com.onlinejudge.problem.repo;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.problem.domain.TestCase;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TestCaseRepository extends JpaRepository<TestCase, UUID> {

    List<TestCase> findByTestSetIdOrderByOrdinal(UUID testSetId);

    List<TestCase> findByTestSetIdAndSampleTrueOrderByOrdinal(UUID testSetId);
}
