package com.onlinejudge.auth.repo;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.onlinejudge.auth.domain.RefreshToken;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface RefreshTokenRepository extends JpaRepository<RefreshToken, UUID> {

    Optional<RefreshToken> findByTokenHash(String tokenHash);

    @Transactional
    @Modifying
    @Query("UPDATE RefreshToken t SET t.revokedAt = :now WHERE t.familyId = :familyId AND t.revokedAt IS NULL")
    int revokeFamily(@Param("familyId") UUID familyId, @Param("now") Instant now);

    // Atomic single-use claim: only one concurrent refresh can rotate a given token.
    @Transactional
    @Modifying
    @Query("UPDATE RefreshToken t SET t.revokedAt = :now, t.replacedById = :replacementId "
            + "WHERE t.id = :id AND t.revokedAt IS NULL")
    int claim(@Param("id") UUID id, @Param("replacementId") UUID replacementId, @Param("now") Instant now);

    @Transactional
    @Modifying
    @Query("UPDATE RefreshToken t SET t.revokedAt = :now WHERE t.userId = :userId AND t.revokedAt IS NULL")
    int revokeAllByUserId(@Param("userId") UUID userId, @Param("now") Instant now);
}
