package com.onlinejudge.user.repo;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.user.domain.User;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserRepository extends JpaRepository<User, UUID> {

    Optional<User> findByEmail(String email);

    boolean existsByEmail(String email);

    boolean existsByUsername(String username);

    List<User> findByIdIn(Collection<UUID> ids);
}
