package com.onlinejudge.notification;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onlinejudge.common.api.ApiResponse;
import com.onlinejudge.common.messaging.NotificationEvent;
import com.onlinejudge.common.messaging.RabbitNames;
import com.onlinejudge.common.security.JwtService;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.common.security.TokenUtils;
import com.onlinejudge.notification.client.ContestTimingClient;
import com.onlinejudge.notification.client.ContestTimingView;
import com.onlinejudge.notification.client.LeaderboardLiveClient;
import com.onlinejudge.notification.client.LiveStandingsView;
import com.onlinejudge.notification.client.SubmissionEventsClient;
import com.onlinejudge.notification.client.SubmissionEventsView;
import com.onlinejudge.notification.client.UserLookupClient;
import com.onlinejudge.notification.domain.Notification;
import com.onlinejudge.notification.repo.NotificationRepository;
import com.onlinejudge.notification.sse.SseRegistry;
import feign.FeignException;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class NotificationFlowIntegrationTest {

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
        registry.add("judge.services.submission-url", () -> "http://localhost:1");
        registry.add("judge.services.leaderboard-url", () -> "http://localhost:1");
        registry.add("judge.services.contest-url", () -> "http://localhost:1");
        registry.add("judge.services.user-url", () -> "http://localhost:1");
        registry.add("judge.sse.heartbeat-ms", () -> "1000");
        registry.add("judge.sse.contest-grace-seconds", () -> "1");
    }

    @MockBean
    private SubmissionEventsClient submissionEvents;
    @MockBean
    private LeaderboardLiveClient leaderboardLive;
    @MockBean
    private ContestTimingClient contestTiming;
    @MockBean
    private UserLookupClient userLookup;

    @LocalServerPort
    private int port;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private RabbitTemplate rabbitTemplate;
    @Autowired
    private NotificationRepository notifications;
    @Autowired
    private SseRegistry registry;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private TestRestTemplate rest;

    private final HttpClient http = HttpClient.newHttpClient();

    // no queue drain here: the exclusive consumer owns notifications-queue (basicConsume
    // from a test would be ACCESS_REFUSED), and tests use fresh user/event ids anyway
    @Test
    void submissionStreamReplayLiveStatusAndFinalClose() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID submissionId = UUID.randomUUID();
        stubEvents(submissionId, owner, "RUNNING",
                event(1, "PENDING", null), event(2, "RUNNING", null));

        try (SseConnection conn = open("/api/submissions/" + submissionId + "/events?token=" + token(owner), null)) {
            assertThat(conn.status()).isEqualTo(200);
            JsonNode first = mapper.readTree(conn.await("status", 5000));
            assertThat(first.get("seq").asInt()).isEqualTo(1);
            JsonNode second = mapper.readTree(conn.await("status", 5000));
            assertThat(second.get("seq").asInt()).isEqualTo(2);

            publishNotification(owner, "STATUS_UPDATE", payload(submissionId, "RUNNING", 3, null));
            JsonNode live = mapper.readTree(conn.await("status", 5000));
            assertThat(live.get("seq").asInt()).isEqualTo(3);

            publishNotification(owner, "VERDICT_READY", payload(submissionId, "AC", 4, 42));
            JsonNode verdict = mapper.readTree(conn.await("verdict", 5000));
            assertThat(verdict.get("final").asBoolean()).isTrue();
            assertThat(verdict.get("status").asText()).isEqualTo("AC");
            assertThat(verdict.get("executionTimeMs").asInt()).isEqualTo(42);
            assertThat(conn.awaitEof(5000)).isTrue();
        }
        // STATUS_UPDATE is transient; only VERDICT_READY is persisted
        assertThat(notifications.findAll().stream()
                .filter(n -> n.getUserId().equals(owner)).count()).isEqualTo(1);
        await(() -> registry.activeCount() == 0);
    }

    @Test
    void submissionStreamResumeReplaysOnlyMissedEvents() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID submissionId = UUID.randomUUID();
        stubEvents(submissionId, owner, "AC",
                event(1, "PENDING", null), event(2, "RUNNING", null), event(3, "AC", 42));

        try (SseConnection conn = open("/api/submissions/" + submissionId + "/events?token=" + token(owner), "2")) {
            assertThat(conn.status()).isEqualTo(200);
            JsonNode verdict = mapper.readTree(conn.await("verdict", 5000));
            assertThat(verdict.get("seq").asInt()).isEqualTo(3);
            assertThat(conn.awaitEof(5000)).isTrue();
            assertThat(conn.frames()).noneMatch(f -> f.event.equals("status"));
        }
    }

    @Test
    void submissionStreamTokenAndOwnershipNegatives() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID submissionId = UUID.randomUUID();
        stubEvents(submissionId, owner, "RUNNING", event(1, "PENDING", null));

        assertThat(statusOf("/api/submissions/" + submissionId + "/events?token=bogus")).isEqualTo(401);
        String singleUse = token(owner);
        try (SseConnection conn = open("/api/submissions/" + submissionId + "/events?token=" + singleUse, null)) {
            assertThat(conn.status()).isEqualTo(200);
        }
        assertThat(statusOf("/api/submissions/" + submissionId + "/events?token=" + singleUse)).isEqualTo(401);
        assertThat(statusOf("/api/submissions/" + submissionId + "/events?token=" + token(UUID.randomUUID())))
                .isEqualTo(403);

        UUID unknown = UUID.randomUUID();
        when(submissionEvents.events(unknown)).thenThrow(notFound());
        assertThat(statusOf("/api/submissions/" + unknown + "/events?token=" + token(owner))).isEqualTo(404);
    }

    @Test
    void userStreamReplayLiveAndIdempotentRedelivery() throws Exception {
        UUID userId = UUID.randomUUID();
        saveNotification(userId, 1);
        saveNotification(userId, 2);

        try (SseConnection conn = open("/api/users/me/events?token=" + token(userId), null)) {
            assertThat(conn.status()).isEqualTo(200);
            assertThat(mapper.readTree(conn.await("notification", 5000)).get("seq").asInt()).isEqualTo(1);
            assertThat(mapper.readTree(conn.await("notification", 5000)).get("seq").asInt()).isEqualTo(2);

            UUID eventId = UUID.randomUUID();
            NotificationEvent event = new NotificationEvent(eventId, userId, "VERDICT_READY",
                    payload(UUID.randomUUID(), "AC", 1, 42), Instant.now(), "trace-test");
            rabbitTemplate.convertAndSend(RabbitNames.NOTIFICATIONS_EXCHANGE, RabbitNames.RK_NOTIFICATION, event);
            JsonNode live = mapper.readTree(conn.await("notification", 5000));
            assertThat(live.get("seq").asInt()).isEqualTo(3);

            rabbitTemplate.convertAndSend(RabbitNames.NOTIFICATIONS_EXCHANGE, RabbitNames.RK_NOTIFICATION, event);
            Thread.sleep(1000);
            assertThat(notifications.findAll().stream().filter(n -> n.getUserId().equals(userId)).count())
                    .isEqualTo(3);
            assertThat(conn.frames()).filteredOn(f -> f.event.equals("notification")).hasSize(3);
        }
    }

    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meters;

    @Test
    void deliveredEventsIncrementSseCounter() throws Exception {
        UUID userId = UUID.randomUUID();
        double before = meters.counter("sse.events.delivered", "kind", "user").count();
        try (SseConnection conn = open("/api/users/me/events?token=" + token(userId), null)) {
            assertThat(conn.status()).isEqualTo(200);
            publishNotification(userId, "VERDICT_READY", payload(UUID.randomUUID(), "AC", 1, 42));
            conn.await("notification", 5000);
        }
        assertThat(meters.counter("sse.events.delivered", "kind", "user").count()).isGreaterThan(before);
    }

    @Test
    void userStreamResumeWithLastEventId() throws Exception {
        UUID userId = UUID.randomUUID();
        saveNotification(userId, 1);
        saveNotification(userId, 2);
        try (SseConnection conn = open("/api/users/me/events?token=" + token(userId), "1")) {
            assertThat(conn.status()).isEqualTo(200);
            JsonNode frame = mapper.readTree(conn.await("notification", 5000));
            assertThat(frame.get("seq").asInt()).isEqualTo(2);
        }
    }

    @Test
    void standingsStreamSnapshotUsernameAndVersionUpdates() throws Exception {
        UUID contestId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Instant now = Instant.now();
        when(contestTiming.timing(contestId)).thenReturn(ApiResponse.ok(
                new ContestTimingView(now.minus(1, ChronoUnit.HOURS), now.plus(1, ChronoUnit.HOURS), 0, "RUNNING")));
        when(userLookup.lookup(anyList())).thenReturn(ApiResponse.ok(
                List.of(new UserLookupClient.UserLookupView(userId, "alice"))));
        when(leaderboardLive.live(contestId)).thenReturn(ApiResponse.ok(
                new LiveStandingsView(contestId, 5, false, List.of(new LiveStandingsView.RowView(1, userId, 2, 35, Map.of())))));

        try (SseConnection conn = open("/api/contests/" + contestId + "/standings/stream?token=" + token(userId), null)) {
            assertThat(conn.status()).isEqualTo(200);
            JsonNode snapshot = mapper.readTree(conn.await("standings", 5000));
            assertThat(snapshot.get("version").asLong()).isEqualTo(5);
            assertThat(snapshot.get("rows").get(0).get("username").asText()).isEqualTo("alice");

            when(leaderboardLive.live(contestId)).thenReturn(ApiResponse.ok(
                    new LiveStandingsView(contestId, 6, false, List.of(new LiveStandingsView.RowView(1, userId, 3, 40, Map.of())))));
            redis.convertAndSend("sse:contest:" + contestId,
                    "{\"contestId\":\"" + contestId + "\",\"version\":6,\"frozen\":false}");
            JsonNode updated = mapper.readTree(conn.await("standings", 5000));
            assertThat(updated.get("version").asLong()).isEqualTo(6);
        }
    }

    @Test
    void standingsFreezeMarkerDetectedBySweep() throws Exception {
        UUID contestId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Instant now = Instant.now();
        // freeze window (1 min before end) starts ~2s from now: flip happens mid-stream
        when(contestTiming.timing(contestId)).thenReturn(ApiResponse.ok(
                new ContestTimingView(now.minus(1, ChronoUnit.HOURS), now.plusSeconds(62), 1, "RUNNING")));
        when(leaderboardLive.live(contestId)).thenReturn(ApiResponse.ok(
                new LiveStandingsView(contestId, 1, false, List.of())));

        try (SseConnection conn = open("/api/contests/" + contestId + "/standings/stream?token=" + token(userId), null)) {
            assertThat(conn.status()).isEqualTo(200);
            conn.await("standings", 5000);
            conn.await("freeze", 8000);
        }
    }

    @Test
    void standingsStreamClosesAfterContestEndPlusGrace() throws Exception {
        UUID contestId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Instant now = Instant.now();
        when(contestTiming.timing(contestId)).thenReturn(ApiResponse.ok(
                new ContestTimingView(now.minus(1, ChronoUnit.HOURS), now.plusSeconds(1), 0, "RUNNING")));
        when(leaderboardLive.live(contestId)).thenReturn(ApiResponse.ok(
                new LiveStandingsView(contestId, 1, false, List.of())));

        try (SseConnection conn = open("/api/contests/" + contestId + "/standings/stream?token=" + token(userId), null)) {
            assertThat(conn.status()).isEqualTo(200);
            conn.await("standings", 5000);
            conn.await("bye", 8000);
            assertThat(conn.awaitEof(5000)).isTrue();
        }
    }

    @Test
    void heartbeatObservedAndCapEvictsOldest() throws Exception {
        UUID userId = UUID.randomUUID();
        List<SseConnection> conns = new ArrayList<>();
        try {
            for (int i = 0; i < 6; i++) {
                conns.add(open("/api/users/me/events?token=" + token(userId), null));
            }
            assertThat(conns.get(0).await("bye", 5000)).contains("evicted");
            assertThat(conns.get(0).awaitEof(5000)).isTrue();
            await(() -> registry.activeCount() == 5);
            conns.get(5).awaitComment("hb", 5000);
        } finally {
            for (SseConnection conn : conns) {
                conn.close();
            }
        }
        await(() -> registry.activeCount() == 0);
    }

    @Test
    void restListAndMarkRead() {
        UUID userId = UUID.randomUUID();
        Notification first = saveNotification(userId, 1);
        saveNotification(userId, 2);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtService.issueAccessToken(userId, Role.USER));

        ResponseEntity<JsonNode> list = rest.exchange("/api/users/me/notifications?afterSeq=0&limit=50",
                HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
        assertThat(list.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(list.getBody().get("data").get("total").asLong()).isEqualTo(2);
        assertThat(list.getBody().get("data").get("nextSeq").asInt()).isEqualTo(2);

        ResponseEntity<JsonNode> read = rest.exchange("/api/users/me/notifications/" + first.getId() + "/read",
                HttpMethod.POST, new HttpEntity<>(headers), JsonNode.class);
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(notifications.findById(first.getId()).orElseThrow().getReadAt()).isNotNull();

        HttpHeaders stranger = new HttpHeaders();
        stranger.setBearerAuth(jwtService.issueAccessToken(UUID.randomUUID(), Role.USER));
        assertThat(rest.exchange("/api/users/me/notifications/" + first.getId() + "/read",
                HttpMethod.POST, new HttpEntity<>(stranger), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.exchange("/api/users/me/notifications", HttpMethod.GET,
                new HttpEntity<>(new HttpHeaders()), JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    private void stubEvents(UUID submissionId, UUID owner, String status, SubmissionEventsView.EventView... events) {
        when(submissionEvents.events(submissionId)).thenReturn(ApiResponse.ok(
                new SubmissionEventsView(submissionId, owner, null, status, List.of(events))));
    }

    private SubmissionEventsView.EventView event(int seq, String status, Integer timeMs) {
        JsonNode detail = timeMs == null ? mapper.createObjectNode()
                : mapper.createObjectNode().put("executionTimeMs", timeMs);
        return new SubmissionEventsView.EventView(seq, status, detail, Instant.now());
    }

    private Map<String, Object> payload(UUID submissionId, String status, int seq, Integer timeMs) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("submissionId", submissionId);
        payload.put("problemId", UUID.randomUUID());
        payload.put("status", status);
        payload.put("seq", seq);
        if (timeMs != null) {
            payload.put("executionTimeMs", timeMs);
        }
        return payload;
    }

    private void publishNotification(UUID userId, String type, Map<String, Object> payload) {
        rabbitTemplate.convertAndSend(RabbitNames.NOTIFICATIONS_EXCHANGE, RabbitNames.RK_NOTIFICATION,
                new NotificationEvent(UUID.randomUUID(), userId, type, payload, Instant.now(), "trace-test"));
    }

    private Notification saveNotification(UUID userId, int seq) {
        Notification n = new Notification();
        n.setId(UUID.randomUUID());
        n.setUserId(userId);
        n.setSeq(seq);
        n.setType("VERDICT_READY");
        n.setPayload("{\"status\":\"AC\"}");
        return notifications.save(n);
    }

    private String token(UUID userId) {
        String token = TokenUtils.generateToken();
        redis.opsForValue().set("sse:token:" + TokenUtils.sha256Hex(token), userId.toString(), Duration.ofSeconds(30));
        return token;
    }

    private int statusOf(String path) throws Exception {
        HttpResponse<InputStream> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            body.readAllBytes();
        }
        return response.statusCode();
    }

    private SseConnection open(String path, String lastEventId) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (lastEventId != null) {
            builder.header("Last-Event-ID", lastEventId);
        }
        HttpResponse<InputStream> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        return new SseConnection(response);
    }

    private FeignException notFound() {
        Request request = Request.create(Request.HttpMethod.GET, "http://localhost:1/internal",
                Map.of(), (byte[]) null, StandardCharsets.UTF_8, null);
        Response response = Response.builder().status(404).reason("Not Found").request(request)
                .headers(Map.of()).build();
        return FeignException.errorStatus("SubmissionEventsClient#events(UUID)", response);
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

    private record Frame(String event, String data, String id) {
    }

    private static final class SseConnection implements AutoCloseable {
        private final HttpResponse<InputStream> response;
        private final List<Frame> frames = new ArrayList<>();
        private final List<String> comments = new ArrayList<>();
        private volatile boolean eof;
        private int cursor;

        SseConnection(HttpResponse<InputStream> response) {
            this.response = response;
            // blocking reader thread: BufferedReader.ready() is false at EOF, so a
            // ready()-polling loop can never observe stream close
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                    String event = null;
                    StringBuilder data = new StringBuilder();
                    String id = null;
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.isEmpty()) {
                            if (event != null) {
                                synchronized (frames) {
                                    frames.add(new Frame(event, data.toString(), id));
                                }
                            }
                            event = null;
                            data.setLength(0);
                            id = null;
                        } else if (line.startsWith(":")) {
                            synchronized (comments) {
                                comments.add(line.substring(1).trim());
                            }
                        } else if (line.startsWith("event:")) {
                            event = line.substring(6).trim();
                        } else if (line.startsWith("data:")) {
                            if (data.length() > 0) {
                                data.append('\n');
                            }
                            data.append(line.substring(5).trim());
                        } else if (line.startsWith("id:")) {
                            id = line.substring(3).trim();
                        }
                    }
                } catch (Exception ignored) {
                    // stream closed by client or server
                } finally {
                    eof = true;
                }
            }, "sse-test-reader");
            reader.setDaemon(true);
            reader.start();
        }

        int status() {
            return response.statusCode();
        }

        List<Frame> frames() {
            synchronized (frames) {
                return List.copyOf(frames);
            }
        }

        String await(String eventName, long timeoutMs) throws Exception {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                synchronized (frames) {
                    while (cursor < frames.size()) {
                        Frame frame = frames.get(cursor++);
                        if (frame.event().equals(eventName)) {
                            return frame.data();
                        }
                    }
                }
                if (eof) {
                    break;
                }
                Thread.sleep(20);
            }
            throw new AssertionError("event '" + eventName + "' not seen within " + timeoutMs + "ms; frames=" + frames());
        }

        void awaitComment(String text, long timeoutMs) throws Exception {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                synchronized (comments) {
                    if (comments.contains(text)) {
                        return;
                    }
                }
                Thread.sleep(20);
            }
            throw new AssertionError("comment '" + text + "' not seen within " + timeoutMs + "ms");
        }

        boolean awaitEof(long timeoutMs) throws Exception {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (eof) {
                    return true;
                }
                Thread.sleep(20);
            }
            return false;
        }

        @Override
        public void close() {
            try {
                response.body().close();
            } catch (Exception ignored) {
                // closing the stream is the point
            }
        }
    }
}