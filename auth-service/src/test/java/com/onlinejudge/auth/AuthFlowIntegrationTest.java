package com.onlinejudge.auth;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.onlinejudge.auth.client.UserClient;
import com.onlinejudge.auth.domain.RefreshToken;
import com.onlinejudge.auth.repo.RefreshTokenRepository;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.AuthenticatedUser;
import com.onlinejudge.common.client.CredentialsRequest;
import com.onlinejudge.common.exception.UnauthorizedException;
import com.onlinejudge.common.security.JwtService;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.common.security.TokenUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class AuthFlowIntegrationTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final String EMAIL = "alice@example.com";
    private static final String PASSWORD = "password123";

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("judge.jwt.secret", () -> "integration-test-secret-0123456789abcdef");
        registry.add("judge.internal.secret", () -> "test-internal-secret");
        registry.add("judge.services.user-url", () -> "http://localhost:1");
    }

    @MockBean
    private UserClient userClient;

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private RefreshTokenRepository tokens;
    @Autowired
    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void stubUserClient() {
        when(userClient.authenticate(any())).thenAnswer(invocation -> {
            CredentialsRequest request = invocation.getArgument(0);
            if (EMAIL.equals(request.email()) && PASSWORD.equals(request.password())) {
                return ApiResponse.ok(new AuthenticatedUser(USER_ID, "alice", Role.USER));
            }
            throw new UnauthorizedException("invalid credentials");
        });
    }

    @Test
    void loginIssuesValidAccessToken() {
        JsonNode data = login();
        assertThat(jwtService.parse(data.get("accessToken").asText()).userId()).isEqualTo(USER_ID);
        assertThat(data.get("expiresIn").asLong()).isEqualTo(900);
    }

    @Test
    void rotationThenReuseRevokesWholeFamily() {
        String firstRefresh = login().get("refreshToken").asText();

        ResponseEntity<JsonNode> rotated = post("/api/auth/refresh", Map.of("refreshToken", firstRefresh), new HttpHeaders());
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
        String secondRefresh = rotated.getBody().get("data").get("refreshToken").asText();
        assertThat(secondRefresh).isNotEqualTo(firstRefresh);

        ResponseEntity<JsonNode> reuse = post("/api/auth/refresh", Map.of("refreshToken", firstRefresh), new HttpHeaders());
        assertThat(reuse.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<JsonNode> familyRevoked = post("/api/auth/refresh", Map.of("refreshToken", secondRefresh), new HttpHeaders());
        assertThat(familyRevoked.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void logoutRevokesFamily() {
        String refresh = login().get("refreshToken").asText();
        assertThat(post("/api/auth/logout", Map.of("refreshToken", refresh), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(post("/api/auth/refresh", Map.of("refreshToken", refresh), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void expiredRefreshRejected() {
        String refresh = login().get("refreshToken").asText();
        RefreshToken stored = tokens.findByTokenHash(TokenUtils.sha256Hex(refresh)).orElseThrow();
        stored.setExpiresAt(Instant.now().minusSeconds(60));
        tokens.save(stored);
        assertThat(post("/api/auth/refresh", Map.of("refreshToken", refresh), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void streamTokenIsSingleUseRedisEntryWith30sTtl() {
        String access = login().get("accessToken").asText();
        HttpHeaders bearer = new HttpHeaders();
        bearer.setBearerAuth(access);

        ResponseEntity<JsonNode> response = rest.exchange("/api/auth/stream-token", HttpMethod.POST,
                new HttpEntity<>(bearer), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        String streamToken = response.getBody().get("data").get("streamToken").asText();

        String key = "sse:token:" + TokenUtils.sha256Hex(streamToken);
        assertThat(redisTemplate.opsForValue().get(key)).isEqualTo(USER_ID.toString());
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isBetween(1L, 30L);

        assertThat(rest.exchange("/api/auth/stream-token", HttpMethod.POST, new HttpEntity<>(new HttpHeaders()), JsonNode.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void badCredentialsRejected() {
        assertThat(post("/api/auth/login", Map.of("email", EMAIL, "password", "wrong"), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void internalRevokeAllKillsRefreshTokens() {
        String refresh = login().get("refreshToken").asText();
        HttpHeaders internal = new HttpHeaders();
        internal.set("X-Internal-Secret", "test-internal-secret");

        assertThat(post("/internal/auth/revoke-all", Map.of("userId", USER_ID.toString()), internal).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(post("/api/auth/refresh", Map.of("refreshToken", refresh), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(post("/internal/auth/revoke-all", Map.of("userId", USER_ID.toString()), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    private JsonNode login() {
        ResponseEntity<JsonNode> response = post("/api/auth/login", Map.of("email", EMAIL, "password", PASSWORD),
                new HttpHeaders());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody().get("data");
    }

    private ResponseEntity<JsonNode> post(String path, Object body, HttpHeaders headers) {
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }
}
