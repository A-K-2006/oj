package com.onlinejudge.common.security;

import java.time.Duration;
import java.util.UUID;

import com.onlinejudge.common.exception.UnauthorizedException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private static final String SECRET = "test-secret-0123456789abcdef-0123456789";
    private final JwtService jwtService = new JwtService(new JwtProperties(SECRET, Duration.ofMinutes(15), "judge-auth"));

    @Test
    void roundTripPreservesIdentity() {
        UUID userId = UUID.randomUUID();
        String token = jwtService.issueAccessToken(userId, Role.ADMIN);
        AuthContext context = jwtService.parse(token);
        assertThat(context.userId()).isEqualTo(userId);
        assertThat(context.role()).isEqualTo(Role.ADMIN);
    }

    @Test
    void expiredTokenRejected() {
        JwtService shortLived = new JwtService(new JwtProperties(SECRET, Duration.ofSeconds(-5), "judge-auth"));
        String token = shortLived.issueAccessToken(UUID.randomUUID(), Role.USER);
        assertThatThrownBy(() -> jwtService.parse(token)).isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void tamperedTokenRejected() {
        String token = jwtService.issueAccessToken(UUID.randomUUID(), Role.USER);
        String[] parts = token.split("\\.");
        char[] payload = parts[1].toCharArray();
        payload[0] = payload[0] == 'A' ? 'B' : 'A';
        parts[1] = new String(payload);
        String tampered = String.join(".", parts);
        assertThatThrownBy(() -> jwtService.parse(tampered)).isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void wrongSecretRejected() {
        JwtService other = new JwtService(new JwtProperties("another-secret-0123456789abcdef-0123456789",
                Duration.ofMinutes(15), "judge-auth"));
        String token = other.issueAccessToken(UUID.randomUUID(), Role.USER);
        assertThatThrownBy(() -> jwtService.parse(token)).isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void shortSecretRefusedAtStartup() {
        assertThatThrownBy(() -> new JwtService(new JwtProperties("too-short", Duration.ofMinutes(15), "judge-auth")))
                .isInstanceOf(IllegalStateException.class);
    }
}
