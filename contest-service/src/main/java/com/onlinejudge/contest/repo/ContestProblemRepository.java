package com.onlinejudge.contest.repo;

import java.util.List;
import java.util.UUID;

import com.onlinejudge.contest.domain.ContestProblem;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ContestProblemRepository
        extends JpaRepository<ContestProblem, ContestProblem.ContestProblemId> {

    List<ContestProblem> findByContestIdOrderByOrdinalAsc(UUID contestId);
}
