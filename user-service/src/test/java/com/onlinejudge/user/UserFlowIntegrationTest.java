package com.onlinejudge.user;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.onlinejudge.common.security.JwtService;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.user.client.AuthInternalClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class UserFlowIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("judge.jwt.secret", () -> "integration-test-secret-0123456789abcdef");
        registry.add("judge.internal.secret", () -> "test-internal-secret");
        registry.add("judge.services.auth-url", () -> "http://localhost:1");
    }

    @MockBean
    private AuthInternalClient authClient;

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JwtService jwtService;

    @Test
    void registerVerifyResetAndAuthenticateFlow() {
        String email = "alice@example.com";

        ResponseEntity<JsonNode> registered = post("/api/users/register",
                Map.of("email", email, "username", "alice", "password", "password123"), new HttpHeaders());
        assertThat(registered.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(registered.getBody().get("success").asBoolean()).isTrue();
        UUID userId = UUID.fromString(registered.getBody().get("data").get("id").asText());

        ResponseEntity<JsonNode> duplicate = post("/api/users/register",
                Map.of("email", email, "username", "alice2", "password", "password123"), new HttpHeaders());
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        String verifyToken = devToken(email, "EMAIL_VERIFY");
        assertThat(post("/api/users/verify-email", Map.of("token", verifyToken), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(post("/api/users/verify-email", Map.of("token", verifyToken), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        HttpHeaders bearer = new HttpHeaders();
        bearer.setBearerAuth(jwtService.issueAccessToken(userId, Role.USER));
        ResponseEntity<JsonNode> me = rest.exchange("/api/users/me", HttpMethod.GET, new HttpEntity<>(bearer), JsonNode.class);
        assertThat(me.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(me.getBody().get("data").get("emailVerified").asBoolean()).isTrue();

        ResponseEntity<JsonNode> patched = rest.exchange("/api/users/me", HttpMethod.PATCH,
                new HttpEntity<>(Map.of("username", "alice-renamed"), bearer), JsonNode.class);
        assertThat(patched.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(patched.getBody().get("data").get("username").asText()).isEqualTo("alice-renamed");

        assertThat(post("/api/users/password-reset/request", Map.of("email", email), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.ACCEPTED);
        String resetToken = devToken(email, "PASSWORD_RESET");
        assertThat(post("/api/users/password-reset/confirm",
                Map.of("token", resetToken, "newPassword", "new-password-456"), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        verify(authClient).revokeAll(argThat(request -> request.userId().equals(userId)));

        HttpHeaders internal = new HttpHeaders();
        internal.set("X-Internal-Secret", "test-internal-secret");
        ResponseEntity<JsonNode> authNew = post("/internal/users/authenticate",
                Map.of("email", email, "password", "new-password-456"), internal);
        assertThat(authNew.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(UUID.fromString(authNew.getBody().get("data").get("userId").asText())).isEqualTo(userId);

        assertThat(post("/internal/users/authenticate",
                Map.of("email", email, "password", "password123"), internal).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(post("/internal/users/authenticate",
                Map.of("email", email, "password", "new-password-456"), new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(rest.getForEntity("/api/users/me", JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void internalBatchLookupReturnsUsernames() {
        String stamp = String.valueOf(System.nanoTime());
        ResponseEntity<JsonNode> registered = post("/api/users/register",
                Map.of("email", "lookup-" + stamp + "@example.com", "username", "lookup" + stamp,
                        "password", "password123"), new HttpHeaders());
        assertThat(registered.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String id = registered.getBody().get("data").get("id").asText();

        HttpHeaders internal = new HttpHeaders();
        internal.set("X-Internal-Secret", "test-internal-secret");
        ResponseEntity<JsonNode> lookup = rest.exchange("/internal/users?ids=" + id, HttpMethod.GET,
                new HttpEntity<>(internal), JsonNode.class);
        assertThat(lookup.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lookup.getBody().get("data").get(0).get("username").asText()).isEqualTo("lookup" + stamp);

        assertThat(rest.exchange("/internal/users?ids=" + id, HttpMethod.GET,
                new HttpEntity<>(new HttpHeaders()), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    private String devToken(String email, String purpose) {
        ResponseEntity<JsonNode> response = rest.getForEntity(
                "/api/dev/tokens?email=" + email + "&purpose=" + purpose, JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody().get("data").get("token").asText();
    }

    private ResponseEntity<JsonNode> post(String path, Object body, HttpHeaders headers) {
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }
}
