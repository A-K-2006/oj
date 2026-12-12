package com.onlinejudge.user.repo;

import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.user.domain.TokenPurpose;
import com.onlinejudge.user.domain.UserToken;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserTokenRepository extends JpaRepository<UserToken, UUID> {

    Optional<UserToken> findByTokenHashAndPurpose(String tokenHash, TokenPurpose purpose);

    void deleteByUserIdAndPurpose(UUID userId, TokenPurpose purpose);
}
