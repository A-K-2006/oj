package com.onlinejudge.contest.repo;

import java.util.UUID;

import com.onlinejudge.contest.domain.Contest;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ContestRepository extends JpaRepository<Contest, UUID> {
}
