package com.onlinejudge.problem.repo;

import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.problem.domain.Tag;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TagRepository extends JpaRepository<Tag, UUID> {

    Optional<Tag> findByName(String name);
}
