package com.onlinejudge.contest;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.client.InternalProblemMetadata;
import com.onlinejudge.common.security.JwtService;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.contest.client.LeaderboardClient;
import com.onlinejudge.contest.client.ProblemClient;
import com.onlinejudge.contest.domain.ContestRegistration;
import com.onlinejudge.contest.repo.ContestRegistrationRepository;
import feign.Request;
import feign.RetryableException;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ContestFlowIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("judge.jwt.secret", () -> "integration-test-secret-0123456789abcdef");
        registry.add("judge.internal.secret", () -> "test-internal-secret");
        registry.add("judge.services.problem-url", () -> "http://localhost:1");
        registry.add("judge.services.leaderboard-url", () -> "http://localhost:1");
    }

    @MockBean
    private ProblemClient problemClient;
    @MockBean
    private LeaderboardClient leaderboardClient;

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private ContestRegistrationRepository registrations;
    @Autowired
    private ObjectMapper mapper;

    @BeforeEach
    void isolate() {
        rest.getRestTemplate().setRequestFactory(new HttpComponentsClientHttpRequestFactory(
                HttpClientBuilder.create().disableAutomaticRetries().build()));
        when(problemClient.problem(any())).thenAnswer(inv -> ApiResponse.ok(new InternalProblemMetadata(
                inv.getArgument(0), 1000, 65536, "EXACT", UUID.randomUUID(), "p", 1, true)));
    }

    @Test
    void adminCreateAssignsLabelsAndDerivedStatus() {
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        ResponseEntity<JsonNode> created = create(admin(), runningBody(List.of(p1, p2)));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode data = created.getBody().get("data");
        assertThat(data.get("status").asText()).isEqualTo("RUNNING");
        String id = data.get("id").asText();

        JsonNode detail = get("/api/contests/" + id, new HttpHeaders()).getBody().get("data");
        JsonNode problems = detail.get("problems");
        assertThat(problems).hasSize(2);
        assertThat(problems.get(0).get("label").asText()).isEqualTo("A");
        assertThat(problems.get(0).get("problemId").asText()).isEqualTo(p1.toString());
        assertThat(problems.get(1).get("label").asText()).isEqualTo("B");
    }

    @Test
    void createRequiresAdmin() {
        Map<String, Object> body = runningBody(List.of(UUID.randomUUID()));
        assertThat(create(auth(UUID.randomUUID(), Role.USER), body).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(create(new HttpHeaders(), body).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void createValidatesProblemsAndFailsClosed() {
        UUID unpublished = UUID.randomUUID();
        when(problemClient.problem(unpublished)).thenReturn(ApiResponse.ok(new InternalProblemMetadata(
                unpublished, 1000, 65536, "EXACT", UUID.randomUUID(), "p", 1, false)));
        assertThat(create(admin(), runningBody(List.of(unpublished))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        UUID unknown = UUID.randomUUID();
        when(problemClient.problem(unknown)).thenReturn(ApiResponse.ok(null));
        assertThat(create(admin(), runningBody(List.of(unknown))).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        when(problemClient.problem(any())).thenThrow(feignDown());
        assertThat(create(admin(), runningBody(List.of(UUID.randomUUID()))).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void registerIsIdempotentAndClosedAfterFinish() {
        String id = create(admin(), runningBody(List.of(UUID.randomUUID()))).getBody().get("data").get("id").asText();
        UUID user = UUID.randomUUID();
        HttpHeaders headers = auth(user, Role.USER);
        assertThat(post("/api/contests/" + id + "/register", null, headers).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post("/api/contests/" + id + "/register", null, headers).getStatusCode()).isEqualTo(HttpStatus.OK);
        long count = registrations.findAll().stream()
                .filter(reg -> reg.getContestId().toString().equals(id) && reg.getUserId().equals(user))
                .count();
        assertThat(count).isEqualTo(1);
        assertThat(post("/api/contests/" + id + "/register", null, new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        Instant now = Instant.now();
        String finished = create(admin(), Map.of("name", "done", "startTime", now.minus(2, ChronoUnit.HOURS),
                "endTime", now.minus(1, ChronoUnit.HOURS), "problemIds", List.of(UUID.randomUUID())))
                .getBody().get("data").get("id").asText();
        assertThat(post("/api/contests/" + finished + "/register", null, headers).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void windowMatrix() {
        Instant now = Instant.now();
        UUID user = UUID.randomUUID();
        UUID registered = UUID.randomUUID();
        HttpHeaders userHeaders = auth(user, Role.USER);

        String running = create(admin(), runningBody(List.of(UUID.randomUUID()))).getBody().get("data").get("id").asText();
        post("/api/contests/" + running + "/register", null, userHeaders);
        assertThat(window(running, user)).isTrue();
        assertThat(window(running, registered)).isFalse();

        String scheduled = create(admin(), Map.of("name", "soon", "startTime", now.plus(1, ChronoUnit.HOURS),
                "endTime", now.plus(2, ChronoUnit.HOURS), "problemIds", List.of(UUID.randomUUID())))
                .getBody().get("data").get("id").asText();
        post("/api/contests/" + scheduled + "/register", null, userHeaders);
        assertThat(window(scheduled, user)).isFalse();

        String finished = create(admin(), Map.of("name", "done", "startTime", now.minus(2, ChronoUnit.HOURS),
                "endTime", now.minus(1, ChronoUnit.HOURS), "problemIds", List.of(UUID.randomUUID())))
                .getBody().get("data").get("id").asText();
        assertThat(window(finished, user)).isFalse();
        assertThat(window(UUID.randomUUID().toString(), user)).isFalse();

        ResponseEntity<JsonNode> noSecret = rest.exchange("/internal/contests/" + running + "/window?userId=" + user,
                HttpMethod.GET, new HttpEntity<>(new HttpHeaders()), JsonNode.class);
        assertThat(noSecret.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void detailsHideProblemIdsBeforeStartForNonRegistrants() {
        Instant now = Instant.now();
        UUID problemId = UUID.randomUUID();
        String id = create(admin(), Map.of("name", "soon", "startTime", now.plus(1, ChronoUnit.HOURS),
                "endTime", now.plus(2, ChronoUnit.HOURS), "problemIds", List.of(problemId)))
                .getBody().get("data").get("id").asText();

        JsonNode anon = get("/api/contests/" + id, new HttpHeaders()).getBody().get("data");
        assertThat(anon.get("problems").get(0).get("label").asText()).isEqualTo("A");
        assertThat(anon.get("problems").get(0).get("problemId").isNull()).isTrue();

        UUID user = UUID.randomUUID();
        HttpHeaders headers = auth(user, Role.USER);
        post("/api/contests/" + id + "/register", null, headers);
        JsonNode registrant = get("/api/contests/" + id, headers).getBody().get("data");
        assertThat(registrant.get("problems").get(0).get("problemId").asText()).isEqualTo(problemId.toString());

        JsonNode adminView = get("/api/contests/" + id, admin()).getBody().get("data");
        assertThat(adminView.get("problems").get(0).get("problemId").asText()).isEqualTo(problemId.toString());
    }

    @Test
    void timingEndpointReturnsWindowFields() {
        String id = create(admin(), runningBody(List.of(UUID.randomUUID()))).getBody().get("data").get("id").asText();
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Secret", "test-internal-secret");
        ResponseEntity<JsonNode> response = rest.exchange("/internal/contests/" + id, HttpMethod.GET,
                new HttpEntity<>(headers), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = response.getBody().get("data");
        assertThat(data.get("status").asText()).isEqualTo("RUNNING");
        assertThat(data.get("freezeMinutes").asInt()).isZero();
        assertThat(Instant.parse(data.get("startTime").asText())).isBefore(Instant.now());
        assertThat(Instant.parse(data.get("endTime").asText())).isAfter(Instant.now());
    }

    @Test
    void standingsProxyPassesThroughAndFailsClosed() {
        String id = create(admin(), runningBody(List.of(UUID.randomUUID()))).getBody().get("data").get("id").asText();
        JsonNode page = mapper.createObjectNode().put("contestId", id).put("total", 0);
        when(leaderboardClient.standings(any(), anyInt(), anyInt())).thenReturn(ApiResponse.ok(page));
        ResponseEntity<JsonNode> ok = get("/api/contests/" + id + "/standings", new HttpHeaders());
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody().get("data").get("contestId").asText()).isEqualTo(id);

        doThrow(feignDown()).when(leaderboardClient).standings(any(), anyInt(), anyInt());
        assertThat(get("/api/contests/" + id + "/standings", new HttpHeaders()).getStatusCode())
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    private boolean window(String contestId, UUID userId) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Secret", "test-internal-secret");
        ResponseEntity<JsonNode> response = rest.exchange(
                "/internal/contests/" + contestId + "/window?userId=" + userId,
                HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody().get("data").get("allowed").asBoolean();
    }

    private Map<String, Object> runningBody(List<UUID> problemIds) {
        Instant now = Instant.now();
        return Map.of("name", "contest-" + UUID.randomUUID(), "startTime", now.minus(10, ChronoUnit.MINUTES),
                "endTime", now.plus(50, ChronoUnit.MINUTES), "problemIds", problemIds);
    }

    private ResponseEntity<JsonNode> create(HttpHeaders headers, Map<String, Object> body) {
        return post("/api/contests", body, headers);
    }

    private ResponseEntity<JsonNode> post(String path, Object body, HttpHeaders headers) {
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path, HttpHeaders headers) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    private HttpHeaders admin() {
        return auth(UUID.randomUUID(), Role.ADMIN);
    }

    private HttpHeaders auth(UUID userId, Role role) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtService.issueAccessToken(userId, role));
        return headers;
    }

    private RetryableException feignDown() {
        Request request = Request.create(Request.HttpMethod.GET, "http://localhost:1/internal",
                Map.of(), (byte[]) null, StandardCharsets.UTF_8, null);
        return new RetryableException(-1, "connection refused", Request.HttpMethod.GET, (Long) null, request);
    }
}
