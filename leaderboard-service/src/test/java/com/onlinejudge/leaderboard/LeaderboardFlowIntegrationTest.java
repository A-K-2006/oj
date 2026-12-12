package com.onlinejudge.leaderboard;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.messaging.LeaderboardUpdate;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.common.security.JwtService;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.leaderboard.client.ContestTiming;
import com.onlinejudge.leaderboard.client.ContestTimingClient;
import com.onlinejudge.leaderboard.domain.ProblemState;
import com.onlinejudge.leaderboard.domain.Standing;
import com.onlinejudge.leaderboard.repo.StandingRepository;
import com.onlinejudge.leaderboard.service.RedisStandingsStore;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class LeaderboardFlowIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static GenericContainer<?> redisContainer = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Container
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3.13-management");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redisContainer::getHost);
        registry.add("spring.data.redis.port", () -> redisContainer.getMappedPort(6379));
        registry.add("spring.rabbitmq.host", rabbit::getHost);
        registry.add("spring.rabbitmq.port", rabbit::getAmqpPort);
        registry.add("spring.rabbitmq.username", rabbit::getAdminUsername);
        registry.add("spring.rabbitmq.password", rabbit::getAdminPassword);
        registry.add("judge.jwt.secret", () -> "integration-test-secret-0123456789abcdef");
        registry.add("judge.internal.secret", () -> "test-internal-secret");
        registry.add("judge.services.contest-url", () -> "http://localhost:1");
    }

    @MockBean
    private ContestTimingClient timingClient;

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private RabbitTemplate rabbitTemplate;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private StandingRepository standings;

    @BeforeEach
    void isolate() {
        rest.getRestTemplate().setRequestFactory(new HttpComponentsClientHttpRequestFactory(
                HttpClientBuilder.create().disableAutomaticRetries().build()));
        while (rabbitTemplate.receive(RabbitNames.LEADERBOARD_DLQ, 300) != null) {
            // discard poison messages from earlier tests
        }
    }

    @Test
    void icpcFixtureEndToEndThroughRabbitMirrorAndZset() {
        UUID contestId = UUID.randomUUID();
        Instant start = Instant.now().minus(60, ChronoUnit.MINUTES);
        stubTiming(contestId, start, Instant.now().plus(60, ChronoUnit.MINUTES), 0);
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();

        publish(contestId, userA, p1, false, "WA", start.plusSeconds(3 * 60));
        publish(contestId, userA, p1, true, "AC", start.plusSeconds(10 * 60));
        publish(contestId, userA, p2, true, "AC", start.plusSeconds(5 * 60));
        publish(contestId, userB, p1, true, "AC", start.plusSeconds(4 * 60));

        await(() -> standing(contestId, userA) != null && standing(contestId, userA).getSolved() == 2);
        await(() -> standing(contestId, userB) != null);
        assertThat(standing(contestId, userA).getPenaltyMinutes()).isEqualTo(35);
        assertThat(standing(contestId, userB).getSolved()).isEqualTo(1);
        assertThat(standing(contestId, userB).getPenaltyMinutes()).isEqualTo(4);
        assertThat(standing(contestId, userA).getPerProblem().get(p1.toString()))
                .isEqualTo(new ProblemState(1, true, 10));

        await(() -> redis.opsForZSet().score(RedisStandingsStore.zsetKey(contestId), userB.toString()) != null);
        assertThat(redis.opsForZSet().score(RedisStandingsStore.zsetKey(contestId), userA.toString()))
                .isEqualTo(2 * 1_000_000_000d - 35);
        assertThat(redis.opsForZSet().score(RedisStandingsStore.zsetKey(contestId), userB.toString()))
                .isEqualTo(1_000_000_000d - 4);

        JsonNode live = get("/api/contests/" + contestId + "/standings/live", new HttpHeaders())
                .getBody().get("data");
        assertThat(live.get("frozen").asBoolean()).isFalse();
        assertThat(live.get("version").asLong()).isGreaterThanOrEqualTo(4);
        JsonNode rows = live.get("rows");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("rank").asInt()).isEqualTo(1);
        assertThat(rows.get(0).get("userId").asText()).isEqualTo(userA.toString());
        assertThat(rows.get(0).get("solved").asInt()).isEqualTo(2);
        assertThat(rows.get(0).get("penaltyMinutes").asLong()).isEqualTo(35);
        assertThat(rows.get(0).get("perProblem").get(p1.toString()).get("solveMinute").asInt()).isEqualTo(10);
        assertThat(rows.get(1).get("userId").asText()).isEqualTo(userB.toString());

        HttpHeaders internal = new HttpHeaders();
        internal.set("X-Internal-Secret", "test-internal-secret");
        JsonNode page = get("/internal/leaderboard/" + contestId + "/standings?page=0&size=50", internal)
                .getBody().get("data");
        assertThat(page.get("total").asLong()).isEqualTo(2);
        assertThat(page.get("rows").get(0).get("userId").asText()).isEqualTo(userA.toString());
    }

    @Test
    void redeliveredEventIsCountedOnce() {
        UUID contestId = UUID.randomUUID();
        Instant start = Instant.now().minus(60, ChronoUnit.MINUTES);
        stubTiming(contestId, start, Instant.now().plus(60, ChronoUnit.MINUTES), 0);
        UUID user = UUID.randomUUID();
        UUID problem = UUID.randomUUID();

        LeaderboardUpdate wrong = new LeaderboardUpdate(UUID.randomUUID(), contestId, user, problem,
                false, 1, start.plusSeconds(3 * 60), "trace-test", "WA");
        rabbitTemplate.convertAndSend(RabbitNames.RESULTS_EXCHANGE, RabbitNames.RK_LEADERBOARD_UPDATE, wrong);
        await(() -> standing(contestId, user) != null
                && standing(contestId, user).getPerProblem().containsKey(problem.toString()));
        rabbitTemplate.convertAndSend(RabbitNames.RESULTS_EXCHANGE, RabbitNames.RK_LEADERBOARD_UPDATE, wrong);
        publish(contestId, user, problem, true, "AC", start.plusSeconds(10 * 60));

        await(() -> standing(contestId, user).getSolved() == 1);
        assertThat(standing(contestId, user).getPenaltyMinutes()).isEqualTo(30);
    }

    @Test
    void poisonEventParksInDlq() {
        UUID unknownContest = UUID.randomUUID();
        publish(unknownContest, UUID.randomUUID(), UUID.randomUUID(), true, "AC", Instant.now());
        LeaderboardUpdate parked = rabbitTemplate.receiveAndConvert(RabbitNames.LEADERBOARD_DLQ, 10_000,
                new ParameterizedTypeReference<LeaderboardUpdate>() {
                });
        assertThat(parked).isNotNull();
        assertThat(parked.contestId()).isEqualTo(unknownContest);
    }

    @Test
    void rebuildRestoresWipedZset() {
        UUID contestId = UUID.randomUUID();
        Instant start = Instant.now().minus(60, ChronoUnit.MINUTES);
        stubTiming(contestId, start, Instant.now().plus(60, ChronoUnit.MINUTES), 0);
        UUID user = UUID.randomUUID();
        publish(contestId, user, UUID.randomUUID(), true, "AC", start.plusSeconds(5 * 60));
        await(() -> redis.opsForZSet().score(RedisStandingsStore.zsetKey(contestId), user.toString()) != null);
        JsonNode before = get("/api/contests/" + contestId + "/standings/live", new HttpHeaders())
                .getBody().get("data").get("rows");

        redis.delete(RedisStandingsStore.zsetKey(contestId));
        HttpHeaders headers = internalAdmin();
        ResponseEntity<JsonNode> rebuilt = rest.exchange("/internal/leaderboard/" + contestId + "/rebuild",
                HttpMethod.POST, new HttpEntity<>(headers), JsonNode.class);
        assertThat(rebuilt.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rebuilt.getBody().get("data").get("rebuiltRows").asInt()).isEqualTo(1);
        JsonNode after = get("/api/contests/" + contestId + "/standings/live", new HttpHeaders())
                .getBody().get("data").get("rows");
        assertThat(after).isEqualTo(before);
    }

    @Test
    void rebuildRequiresAdminAndInternalSecret() {
        UUID contestId = UUID.randomUUID();
        HttpHeaders userOnly = internalAdmin();
        userOnly.setBearerAuth(jwtService.issueAccessToken(UUID.randomUUID(), Role.USER));
        assertThat(postRebuild(contestId, userOnly).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        HttpHeaders noSecret = new HttpHeaders();
        noSecret.setBearerAuth(jwtService.issueAccessToken(UUID.randomUUID(), Role.ADMIN));
        assertThat(postRebuild(contestId, noSecret).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(postRebuild(contestId, new HttpHeaders()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void frozenContestUpdatesMirrorButNotZset() {
        UUID contestId = UUID.randomUUID();
        Instant start = Instant.now().minus(60, ChronoUnit.MINUTES);
        stubTiming(contestId, start, Instant.now().plus(10, ChronoUnit.MINUTES), 30);
        UUID user = UUID.randomUUID();
        publish(contestId, user, UUID.randomUUID(), true, "AC", start.plusSeconds(5 * 60));

        await(() -> standing(contestId, user) != null && standing(contestId, user).getSolved() == 1);
        assertThat(redis.opsForZSet().size(RedisStandingsStore.zsetKey(contestId))).isZero();
        assertThat(redis.opsForValue().get(RedisStandingsStore.dirtyKey(contestId))).isEqualTo("1");
        JsonNode live = get("/api/contests/" + contestId + "/standings/live", new HttpHeaders())
                .getBody().get("data");
        assertThat(live.get("frozen").asBoolean()).isTrue();
        assertThat(live.get("rows")).isEmpty();
    }

    @Test
    void firstLiveReadAfterEndReplaysFrozenUpdates() {
        UUID contestId = UUID.randomUUID();
        Instant start = Instant.now().minus(2, ChronoUnit.HOURS);
        stubTiming(contestId, start, Instant.now().minus(1, ChronoUnit.MINUTES), 30);
        UUID user = UUID.randomUUID();
        Standing row = new Standing();
        row.setContestId(contestId);
        row.setUserId(user);
        row.setSolved(1);
        row.setPenaltyMinutes(5);
        row.setUpdatedAt(Instant.now());
        standings.save(row);
        redis.opsForValue().set(RedisStandingsStore.dirtyKey(contestId), "1");

        JsonNode live = get("/api/contests/" + contestId + "/standings/live", new HttpHeaders())
                .getBody().get("data");
        assertThat(live.get("frozen").asBoolean()).isFalse();
        assertThat(live.get("rows")).hasSize(1);
        assertThat(live.get("rows").get(0).get("solved").asInt()).isEqualTo(1);
        assertThat(redis.hasKey(RedisStandingsStore.dirtyKey(contestId))).isFalse();
        assertThat(redis.opsForZSet().score(RedisStandingsStore.zsetKey(contestId), user.toString()))
                .isEqualTo(1_000_000_000d - 5);
    }

    @Test
    void equalScoresRankByUserIdAscending() {
        UUID contestId = UUID.randomUUID();
        Instant start = Instant.now().minus(60, ChronoUnit.MINUTES);
        stubTiming(contestId, start, Instant.now().plus(60, ChronoUnit.MINUTES), 0);
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        publish(contestId, userA, UUID.randomUUID(), true, "AC", start.plusSeconds(5 * 60));
        publish(contestId, userB, UUID.randomUUID(), true, "AC", start.plusSeconds(5 * 60));
        await(() -> redis.opsForZSet().size(RedisStandingsStore.zsetKey(contestId)) == 2);

        JsonNode rows = get("/api/contests/" + contestId + "/standings/live", new HttpHeaders())
                .getBody().get("data").get("rows");
        String first = userA.toString().compareTo(userB.toString()) < 0 ? userA.toString() : userB.toString();
        assertThat(rows.get(0).get("userId").asText()).isEqualTo(first);
    }

    private void stubTiming(UUID contestId, Instant start, Instant end, int freezeMinutes) {
        when(timingClient.timing(contestId)).thenReturn(ApiResponse.ok(
                new ContestTiming(start, end, freezeMinutes, "RUNNING")));
    }

    private void publish(UUID contestId, UUID userId, UUID problemId, boolean accepted, String status,
                         Instant submittedAt) {
        rabbitTemplate.convertAndSend(RabbitNames.RESULTS_EXCHANGE, RabbitNames.RK_LEADERBOARD_UPDATE,
                new LeaderboardUpdate(UUID.randomUUID(), contestId, userId, problemId, accepted, 1,
                        submittedAt, "trace-test", status));
    }

    private Standing standing(UUID contestId, UUID userId) {
        return standings.findById(new Standing.StandingId(contestId, userId)).orElse(null);
    }

    private ResponseEntity<JsonNode> postRebuild(UUID contestId, HttpHeaders headers) {
        return rest.exchange("/internal/leaderboard/" + contestId + "/rebuild", HttpMethod.POST,
                new HttpEntity<>(headers), JsonNode.class);
    }

    private ResponseEntity<JsonNode> get(String path, HttpHeaders headers) {
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }

    private HttpHeaders internalAdmin() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Internal-Secret", "test-internal-secret");
        headers.setBearerAuth(jwtService.issueAccessToken(UUID.randomUUID(), Role.ADMIN));
        return headers;
    }

    private static void await(Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (Boolean.TRUE.equals(condition.get())) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("condition not met within 10s");
    }
}
