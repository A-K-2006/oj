package com.onlinejudge.user.service;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.common.exception.BadRequestException;
import com.onlinejudge.common.security.TokenUtils;
import com.onlinejudge.user.domain.TokenPurpose;
import com.onlinejudge.user.domain.UserToken;
import com.onlinejudge.user.repo.UserTokenRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TokenService {

    private final UserTokenRepository tokens;

    public TokenService(UserTokenRepository tokens) {
        this.tokens = tokens;
    }

    public String createToken(UUID userId, TokenPurpose purpose, Duration ttl) {
        String token = TokenUtils.generateToken();
        UserToken entity = new UserToken();
        entity.setUserId(userId);
        entity.setPurpose(purpose);
        entity.setTokenHash(TokenUtils.sha256Hex(token));
        entity.setExpiresAt(Instant.now().plus(ttl));
        tokens.save(entity);
        return token;
    }

    @Transactional
    public UUID consume(String token, TokenPurpose purpose) {
        UserToken entity = tokens.findByTokenHashAndPurpose(TokenUtils.sha256Hex(token), purpose)
                .orElseThrow(() -> new BadRequestException("invalid or expired token"));
        if (entity.getUsedAt() != null || entity.getExpiresAt().isBefore(Instant.now())) {
            throw new BadRequestException("invalid or expired token");
        }
        entity.setUsedAt(Instant.now());
        return entity.getUserId();
    }
}
