package com.onlinejudge.problem;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.onlinejudge.common.security.JwtService;
import com.onlinejudge.common.security.Role;
import com.onlinejudge.common.security.TokenUtils;
import com.onlinejudge.problem.service.TestSetZipParserTest;
import com.onlinejudge.problem.storage.MinioProperties;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ProblemFlowIntegrationTest {

    private static final String INTERNAL_SECRET = "test-internal-secret";

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @Container
    static GenericContainer<?> minio = new GenericContainer<>("bitnamilegacy/minio:2025.7.23-debian-12-r5")
            .withExposedPorts(9000)
            .withEnv("MINIO_ROOT_USER", "judgeadmin")
            .withEnv("MINIO_ROOT_PASSWORD", "judgeadmin")
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000).withStartupTimeout(Duration.ofSeconds(90)));

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("judge.minio.endpoint", () -> "http://" + minio.getHost() + ":" + minio.getMappedPort(9000));
        registry.add("judge.jwt.secret", () -> "integration-test-secret-0123456789abcdef");
        registry.add("judge.internal.secret", () -> INTERNAL_SECRET);
    }

    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private MinioClient minioClient;
    @Autowired
    private MinioProperties minioProperties;
    @Autowired
    private StringRedisTemplate redisTemplate;

    private final UUID adminId = UUID.randomUUID();
    private final UUID userId = UUID.randomUUID();

    @Test
    void uploadVersioningSamplesAndChecksums() throws Exception {
        String slug = "two-sum-" + UUID.randomUUID();
        ResponseEntity<JsonNode> created = post("/api/problems", Map.of(
                "slug", slug, "title", "Two Sum", "statementMd", "# Two Sum\nAdd two numbers.",
                "difficulty", "EASY", "tags", new String[]{"math", "dp"},
                "timeLimitMs", 1000, "memoryLimitKb", 65536), adminHeaders());
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID problemId = UUID.fromString(created.getBody().get("data").get("id").asText());

        byte[] v1 = TestSetZipParserTest.zip("1.in", "1 2\n", "1.out", "3\n", "2.in", "5 7\n", "2.out", "12\n");
        ResponseEntity<JsonNode> uploaded = upload(problemId, v1, 1, adminHeaders());
        assertThat(uploaded.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode set1 = uploaded.getBody().get("data");
        assertThat(set1.get("version").asInt()).isEqualTo(1);
        assertThat(set1.get("numTests").asInt()).isEqualTo(2);
        assertThat(set1.get("active").asBoolean()).isTrue();
        UUID set1Id = UUID.fromString(set1.get("id").asText());

        ResponseEntity<JsonNode> detail = rest.getForEntity("/api/problems/" + slug, JsonNode.class);
        assertThat(detail.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode data = detail.getBody().get("data");
        assertThat(data.get("testSetVersion").asInt()).isEqualTo(1);
        assertThat(data.get("samples")).hasSize(1);
        assertThat(data.get("samples").get(0).get("input").asText()).isEqualTo("1 2\n");
        assertThat(data.get("samples").get(0).get("output").asText()).isEqualTo("3\n");

        HttpHeaders internal = new HttpHeaders();
        internal.set("X-Internal-Secret", INTERNAL_SECRET);
        ResponseEntity<JsonNode> meta = rest.exchange("/internal/test-sets/" + set1Id, HttpMethod.GET,
                new HttpEntity<>(internal), JsonNode.class);
        assertThat(meta.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode metaData = meta.getBody().get("data");

        // Verify stored bytes against metadata hashes, then recompute the set checksum.
        StringBuilder manifest = new StringBuilder();
        for (JsonNode tc : metaData.get("tests")) {
            byte[] input = download(tc.get("inputKey").asText());
            byte[] output = download(tc.get("outputKey").asText());
            assertThat(TokenUtils.sha256Hex(input)).isEqualTo(tc.get("inputSha256").asText());
            assertThat(TokenUtils.sha256Hex(output)).isEqualTo(tc.get("outputSha256").asText());
            manifest.append(tc.get("ordinal").asInt()).append(':')
                    .append(TokenUtils.sha256Hex(input)).append(':')
                    .append(TokenUtils.sha256Hex(output)).append('\n');
        }
        assertThat(TokenUtils.sha256Hex(manifest.toString())).isEqualTo(metaData.get("checksum").asText());

        byte[] v2 = TestSetZipParserTest.zip("1.in", "9 9\n", "1.out", "18\n",
                "2.in", "1 1\n", "2.out", "2\n", "3.in", "0 0\n", "3.out", "0\n");
        ResponseEntity<JsonNode> uploaded2 = upload(problemId, v2, 2, adminHeaders());
        assertThat(uploaded2.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(uploaded2.getBody().get("data").get("version").asInt()).isEqualTo(2);

        ResponseEntity<JsonNode> history = rest.exchange("/api/problems/" + problemId + "/test-sets",
                HttpMethod.GET, new HttpEntity<>(adminHeaders()), JsonNode.class);
        assertThat(history.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode sets = history.getBody().get("data");
        assertThat(sets).hasSize(2);
        assertThat(sets.get(0).get("version").asInt()).isEqualTo(2);
        assertThat(sets.get(0).get("active").asBoolean()).isTrue();
        assertThat(sets.get(1).get("version").asInt()).isEqualTo(1);
        assertThat(sets.get(1).get("active").asBoolean()).isFalse();

        ResponseEntity<JsonNode> detail2 = rest.getForEntity("/api/problems/" + slug, JsonNode.class);
        assertThat(detail2.getBody().get("data").get("testSetVersion").asInt()).isEqualTo(2);
        assertThat(detail2.getBody().get("data").get("samples")).hasSize(2);
    }

    @Test
    void rbacAndInvalidArchives() {
        String slug = "rbac-" + UUID.randomUUID();
        Map<String, Object> problem = Map.of("slug", slug, "title", "RBAC", "statementMd", "x", "difficulty", "EASY");

        assertThat(post("/api/problems", problem, userHeaders()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(post("/api/problems", problem, new HttpHeaders()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        ResponseEntity<JsonNode> created = post("/api/problems", problem, adminHeaders());
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID problemId = UUID.fromString(created.getBody().get("data").get("id").asText());

        byte[] missingPair = TestSetZipParserTest.zip("1.in", "a");
        assertThat(upload(problemId, missingPair, 1, adminHeaders()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        byte[] badName = TestSetZipParserTest.zip("evil.sh", "rm -rf", "1.out", "x");
        assertThat(upload(problemId, badName, 1, adminHeaders()).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        byte[] good = TestSetZipParserTest.zip("1.in", "a", "1.out", "b");
        assertThat(upload(problemId, good, 1, userHeaders()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void listFiltersAndCacheInvalidation() {
        String slugEasy = "graphs-easy-" + UUID.randomUUID();
        String slugHard = "dp-hard-" + UUID.randomUUID();
        UUID easyId = UUID.fromString(post("/api/problems", Map.of("slug", slugEasy, "title", "T1", "statementMd", "x",
                "difficulty", "EASY", "tags", new String[]{"graphs"}), adminHeaders())
                .getBody().get("data").get("id").asText());
        assertThat(post("/api/problems", Map.of("slug", slugHard, "title", "T2",
                "statementMd", "x", "difficulty", "HARD", "tags", new String[]{"dp"}), adminHeaders())
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);

        ResponseEntity<JsonNode> filtered = rest.getForEntity(
                "/api/problems?difficulty=EASY&tag=graphs&size=100", JsonNode.class);
        assertThat(filtered.getStatusCode()).isEqualTo(HttpStatus.OK);
        boolean foundEasy = false;
        for (JsonNode item : filtered.getBody().get("data").get("content")) {
            assertThat(item.get("slug").asText()).isNotEqualTo(slugHard);
            if (item.get("slug").asText().equals(slugEasy)) {
                foundEasy = true;
            }
        }
        assertThat(foundEasy).isTrue();

        assertThat(rest.getForEntity("/api/problems/" + slugEasy, JsonNode.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(redisTemplate.hasKey("problem:detail:" + slugEasy)).isTrue();

        ResponseEntity<JsonNode> updated = rest.exchange("/api/problems/" + easyId, HttpMethod.PUT,
                new HttpEntity<>(Map.of("title", "Renamed"), adminHeaders()), JsonNode.class);
        assertThat(updated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(redisTemplate.hasKey("problem:detail:" + slugEasy)).isFalse();

        ResponseEntity<JsonNode> after = rest.getForEntity("/api/problems/" + slugEasy, JsonNode.class);
        assertThat(after.getBody().get("data").get("title").asText()).isEqualTo("Renamed");
    }

    private byte[] download(String key) throws Exception {
        try (var stream = minioClient.getObject(GetObjectArgs.builder()
                .bucket(minioProperties.bucket()).object(key).build())) {
            return stream.readAllBytes();
        }
    }

    private ResponseEntity<JsonNode> upload(UUID problemId, byte[] zip, int sampleCount, HttpHeaders headers) {
        HttpHeaders multipart = new HttpHeaders();
        multipart.addAll(headers);
        multipart.setContentType(MediaType.MULTIPART_FORM_DATA);
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", new ByteArrayResource(zip) {
            @Override
            public String getFilename() {
                return "tests.zip";
            }
        });
        body.add("sampleCount", String.valueOf(sampleCount));
        return rest.exchange("/api/problems/" + problemId + "/test-sets", HttpMethod.POST,
                new HttpEntity<>(body, multipart), JsonNode.class);
    }

    private HttpHeaders adminHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtService.issueAccessToken(adminId, Role.ADMIN));
        return headers;
    }

    private HttpHeaders userHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(jwtService.issueAccessToken(userId, Role.USER));
        return headers;
    }

    private ResponseEntity<JsonNode> post(String path, Object body, HttpHeaders headers) {
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }
}
