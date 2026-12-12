package com.onlinejudge.gateway;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import com.onlinejudge.common.security.JwtProperties;
import com.onlinejudge.common.security.JwtService;
import com.onlinejudge.common.security.Role;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.WebClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient(timeout = "20000")
@Testcontainers
class GatewayFlowIntegrationTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final String SECRET = "gateway-test-secret-0123456789abcdef";

    private static HttpServer stub;
    private static String stubBase;
    private static final Map<String, Recorded> RECORDED = new ConcurrentHashMap<>();

    record Recorded(String path, String query, HttpHeaders headers) {}

    private static HttpHeaders copy(com.sun.net.httpserver.Headers headers) {
        HttpHeaders result = new HttpHeaders();
        result.putAll(headers);
        return result;
    }

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("judge.jwt.secret", () -> SECRET);
        for (String svc : List.of("user", "auth", "problem", "submission", "contest", "notification")) {
            registry.add("judge.gateway." + svc + "-url", () -> stubBase);
        }
        // dead upstream for the circuit-breaker test (connection refused)
        registry.add("judge.gateway.leaderboard-url", () -> "http://localhost:1");
    }

    @BeforeAll
    static void startStub() throws Exception {
        stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.setExecutor(Executors.newCachedThreadPool());
        stub.createContext("/", exchange -> {
            RECORDED.put(exchange.getRequestURI().getPath(), new Recorded(
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getQuery(),
                    copy(exchange.getRequestHeaders())));
            byte[] body = "{\"stub\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            // real services echo the trace header back (common TraceIdFilter)
            String trace = exchange.getRequestHeaders().getFirst("X-Trace-Id");
            if (trace != null) {
                exchange.getResponseHeaders().set("X-Trace-Id", trace);
            }
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        stub.createContext("/api/users/me/events", exchange -> {
            RECORDED.put(exchange.getRequestURI().getPath(), new Recorded(
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getQuery(),
                    copy(exchange.getRequestHeaders())));
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write("event:ping\ndata:one\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
                // longer than the gateway's 5s default response-timeout: only the SSE
                // route's metadata override (-1) lets this second event through
                Thread.sleep(6000);
                os.write("event:pong\ndata:two\n\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        stub.start();
        stubBase = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @LocalServerPort
    private int port;

    private WebClient web;

    @Autowired
    private WebTestClient client;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private StringRedisTemplate redisTemplate;
    @Autowired
    private CircuitBreakerRegistry breakers;
    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meters;

    @BeforeEach
    void reset() {
        web = WebClient.create("http://localhost:" + port);
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        RECORDED.clear();
    }

    private String token(Role role) {
        return jwtService.issueAccessToken(USER_ID, role);
    }

    private int status(String path, String bearer) {
        WebClient.RequestHeadersSpec<?> spec = web.get().uri(path);
        if (bearer != null) {
            spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
        }
        return spec.exchangeToMono(response -> response.releaseBody().thenReturn(response.statusCode().value())).block();
    }

    @Test
    void publicRouteProxiesWithoutToken() {
        assertThat(status("/api/contests", null)).isEqualTo(200);
        assertThat(RECORDED.get("/api/contests")).isNotNull();
    }

    @Test
    void traceIdGeneratedAndForwarded() {
        client.get().uri("/api/contests").exchange()
                .expectStatus().isOk()
                .expectHeader().valueMatches("X-Trace-Id", ".+");
        assertThat(RECORDED.get("/api/contests").headers().getFirst("X-Trace-Id")).isNotBlank();
    }

    @Test
    void clientTraceIdPreserved() {
        client.get().uri("/api/contests").header("X-Trace-Id", "gate-trace-123").exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Trace-Id", "gate-trace-123");
        assertThat(RECORDED.get("/api/contests").headers().getFirst("X-Trace-Id")).isEqualTo("gate-trace-123");
    }

    @Test
    void requiredAuthRejectsMissingToken() {
        client.get().uri("/api/users/me").exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.traceId").isNotEmpty();
        assertThat(RECORDED.get("/api/users/me")).isNull();
    }

    @Test
    void validJwtForwardsIdentityHeaders() {
        assertThat(status("/api/users/me", token(Role.ADMIN))).isEqualTo(200);
        Recorded recorded = RECORDED.get("/api/users/me");
        assertThat(recorded.headers().getFirst("X-User-Id")).isEqualTo(USER_ID.toString());
        assertThat(recorded.headers().getFirst("X-User-Role")).isEqualTo("ADMIN");
    }

    @Test
    void spoofedIdentityHeadersStrippedOnPublicRoute() {
        client.get().uri("/api/contests")
                .header("X-User-Id", "evil").header("X-User-Role", "ADMIN")
                .exchange().expectStatus().isOk();
        Recorded recorded = RECORDED.get("/api/contests");
        assertThat(recorded.headers().getFirst("X-User-Id")).isNull();
        assertThat(recorded.headers().getFirst("X-User-Role")).isNull();
    }

    @Test
    void spoofedIdentityHeadersOverwrittenOnAuthenticatedRoute() {
        client.get().uri("/api/users/me")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(Role.USER))
                .header("X-User-Id", "evil").header("X-User-Role", "ADMIN")
                .exchange().expectStatus().isOk();
        Recorded recorded = RECORDED.get("/api/users/me");
        assertThat(recorded.headers().getFirst("X-User-Id")).isEqualTo(USER_ID.toString());
        assertThat(recorded.headers().getFirst("X-User-Role")).isEqualTo("USER");
    }

    @Test
    void invalidTokenRejectedEvenOnPublicRoute() {
        assertThat(status("/api/contests", "not-a-jwt")).isEqualTo(401);
        assertThat(RECORDED.get("/api/contests")).isNull();
    }

    @Test
    void expiredTokenRejected() {
        JwtService expiredIssuer = new JwtService(new JwtProperties(SECRET, Duration.ofSeconds(-10), "judge-auth"));
        assertThat(status("/api/users/me", expiredIssuer.issueAccessToken(USER_ID, Role.USER))).isEqualTo(401);
    }

    @Test
    void internalPathsBlockedAtEdge() {
        assertThat(status("/internal/whatever", token(Role.ADMIN))).isEqualTo(404);
        assertThat(RECORDED.get("/internal/whatever")).isNull();
    }

    @Test
    void unknownPathNotRouted() {
        assertThat(status("/api/definitely-not-a-route", null)).isEqualTo(404);
    }

    private List<Integer> flood(String path, String bearer, int count) {
        return Flux.range(0, count)
                .flatMap(i -> {
                    WebClient.RequestHeadersSpec<?> spec = web.get().uri(path);
                    if (bearer != null) {
                        spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + bearer);
                    }
                    return spec.exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode().value()));
                }, 10)
                .collectList()
                .block();
    }

    @Test
    void anonymousFloodHits429AndUserTierGetsHigherBurst() {
        List<Integer> anon = flood("/api/contests", null, 60);
        long anonOk = anon.stream().filter(s -> s == 200).count();
        assertThat(anon.stream().filter(s -> s == 429).count()).isPositive();
        // burst 20 is the floor; slow runs refill at 10/s on top, so no exact upper bound
        assertThat(anonOk).isGreaterThanOrEqualTo(20);

        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });

        List<Integer> user = flood("/api/users/me", token(Role.USER), 60);
        long userOk = user.stream().filter(s -> s == 200).count();
        assertThat(user.stream().filter(s -> s == 429).count()).isPositive();
        assertThat(userOk).isGreaterThanOrEqualTo(40);
    }

    @Test
    void requestTimerRecordsProxiedAndRateLimitedTraffic() {
        List<Integer> statuses = flood("/api/contests", null, 60);
        assertThat(statuses).contains(200, 429);
        // doFinally runs server-side after the write; poll briefly for the last samples
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            boolean ok = meters.find("gateway.requests").tags("status", "200").timer() != null
                    && meters.find("gateway.requests").tags("status", "429").timer() != null;
            if (ok) {
                break;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertThat(meters.get("gateway.requests").tags("status", "200").timer().count()).isPositive();
        assertThat(meters.get("gateway.requests").tags("status", "429").timer().count()).isPositive();
    }

    @Test
    void breakerOpensOnDeadDependencyAndServesFallback() {
        for (int i = 0; i < 12; i++) {
            client.get().uri("/api/contests/" + UUID.randomUUID() + "/standings/live").exchange()
                    .expectStatus().isEqualTo(503)
                    .expectBody().jsonPath("$.error.code").isEqualTo("SERVICE_UNAVAILABLE");
        }
        assertThat(breakers.circuitBreaker("leaderboardService").getState())
                .isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    void ssePassthroughStreamsWithoutTimeoutOrBuffering() {
        List<Long> arrivals = new CopyOnWriteArrayList<>();
        List<ServerSentEvent<String>> events = client.get()
                .uri("/api/users/me/events?token=stream-abc")
                .accept(org.springframework.http.MediaType.TEXT_EVENT_STREAM)
                .exchange()
                .expectStatus().isOk()
                .returnResult(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                .getResponseBody()
                .doOnNext(event -> arrivals.add(System.nanoTime()))
                .collectList()
                .block(Duration.ofSeconds(15));

        assertThat(events).hasSize(2);
        assertThat(events.get(0).event()).isEqualTo("ping");
        assertThat(events.get(1).event()).isEqualTo("pong");
        long gapMs = (arrivals.get(1) - arrivals.get(0)) / 1_000_000;
        assertThat(gapMs).isGreaterThan(4000);
        assertThat(RECORDED.get("/api/users/me/events").query()).contains("token=stream-abc");
    }
}
