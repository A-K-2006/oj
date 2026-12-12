package com.onlinejudge.auth.service;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import com.onlinejudge.auth.api.dto.LoginRequest;
import com.onlinejudge.auth.api.dto.StreamTokenResponse;
import com.onlinejudge.auth.api.dto.TokenResponse;
import com.onlinejudge.auth.client.UserClient;
import com.onlinejudge.auth.domain.RefreshToken;
import com.onlinejudge.auth.repo.RefreshTokenRepository;
import com.onlinejudge.common.client.AuthenticatedUser;
import com.onlinejudge.common.client.CredentialsRequest;
import com.onlinejudge.common.exception.UnauthorizedException;
import com.onlinejudge.common.security.JwtProperties;
import com.onlinejudge.common.security.JwtService;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.common.security.TokenUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private static final Duration REFRESH_TTL = Duration.ofDays(30);
    private static final Duration STREAM_TOKEN_TTL = Duration.ofSeconds(30);
    private static final String STREAM_TOKEN_PREFIX = "sse:token:";

    private final UserClient userClient;
    private final RefreshTokenRepository tokens;
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;
    private final StringRedisTemplate redis;

    public AuthService(UserClient userClient, RefreshTokenRepository tokens, JwtService jwtService,
                       JwtProperties jwtProperties, StringRedisTemplate redis) {
        this.userClient = userClient;
        this.tokens = tokens;
        this.jwtService = jwtService;
        this.jwtProperties = jwtProperties;
        this.redis = redis;
    }

    public TokenResponse login(LoginRequest request) {
        AuthenticatedUser user = userClient
                .authenticate(new CredentialsRequest(request.email(), request.password()))
                .getData();
        return issuePair(user.userId(), user.role(), UUID.randomUUID());
    }

    // Deliberately not @Transactional: each step commits independently so that family
    // revocation on reuse detection survives the 401 being thrown afterwards.
    public TokenResponse refresh(String rawToken) {
        RefreshToken current = tokens.findByTokenHash(TokenUtils.sha256Hex(rawToken))
                .orElseThrow(() -> new UnauthorizedException("invalid refresh token"));
        if (current.getRevokedAt() != null) {
            tokens.revokeFamily(current.getFamilyId(), Instant.now());
            throw new UnauthorizedException("refresh token reuse detected");
        }
        if (current.getExpiresAt().isBefore(Instant.now())) {
            throw new UnauthorizedException("refresh token expired");
        }

        String newRawToken = TokenUtils.generateToken();
        RefreshToken next = newToken(current.getUserId(), current.getRole(), current.getFamilyId(), newRawToken);
        tokens.save(next);

        int claimed = tokens.claim(current.getId(), next.getId(), Instant.now());
        if (claimed == 0) {
            tokens.revokeFamily(current.getFamilyId(), Instant.now());
            throw new UnauthorizedException("refresh token reuse detected");
        }
        String accessToken = jwtService.issueAccessToken(current.getUserId(), current.getRole());
        return new TokenResponse(accessToken, newRawToken, jwtProperties.accessTtl().toSeconds());
    }

    public void logout(String rawToken) {
        tokens.findByTokenHash(TokenUtils.sha256Hex(rawToken))
                .ifPresent(token -> tokens.revokeFamily(token.getFamilyId(), Instant.now()));
    }

    public void revokeAll(UUID userId) {
        tokens.revokeAllByUserId(userId, Instant.now());
    }

    public StreamTokenResponse streamToken(UUID userId) {
        String token = TokenUtils.generateToken();
        redis.opsForValue().set(STREAM_TOKEN_PREFIX + TokenUtils.sha256Hex(token), userId.toString(), STREAM_TOKEN_TTL);
        return new StreamTokenResponse(token, STREAM_TOKEN_TTL.toSeconds());
    }

    private TokenResponse issuePair(UUID userId, Role role, UUID familyId) {
        String rawRefreshToken = TokenUtils.generateToken();
        tokens.save(newToken(userId, role, familyId, rawRefreshToken));
        String accessToken = jwtService.issueAccessToken(userId, role);
        return new TokenResponse(accessToken, rawRefreshToken, jwtProperties.accessTtl().toSeconds());
    }

    private RefreshToken newToken(UUID userId, Role role, UUID familyId, String rawToken) {
        RefreshToken token = new RefreshToken();
        token.setUserId(userId);
        token.setRole(role);
        token.setFamilyId(familyId);
        token.setTokenHash(TokenUtils.sha256Hex(rawToken));
        token.setExpiresAt(Instant.now().plus(REFRESH_TTL));
        return token;
    }
}
