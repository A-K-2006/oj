# Online Judge — Phase 0 Architecture

Status: **approved 2026-11-28**. All five scope cuts (ADR-12…16), the single-priority-queue
deviation (ADR-05), and the defaults batch (ADR-17) were approved as proposed.

Positioning vs the other portfolio projects: UPLINK = "one stateful real-time service scaled
horizontally", Relay = "service boundaries + durable partitioned log (Kafka)". This project's
story is **async job orchestration and untrusted-code execution**: transactional outbox →
priority queue → horizontally scaled sandboxed workers → verdict pipeline → live push.

## 1. Component diagram

```mermaid
flowchart LR
    Client["Browser / k6<br/>(REST + EventSource)"]

    subgraph Edge["Edge"]
        GW["api-gateway<br/>Spring Cloud Gateway<br/>JWT validation · Redis rate limit<br/>SSE passthrough (no buffering)"]
    end

    subgraph Services["Stateless services (Spring Boot 3, servlet)"]
        US["user-service"]
        AS["auth-service"]
        PS["problem-service"]
        SS["submission-service<br/>+ outbox poller"]
        CS["contest-service"]
        LS["leaderboard-service"]
        NS["notification-service<br/>single SSE edge"]
    end

    subgraph Workers["Judge tier"]
        JW["judge-worker ×N<br/>stateless, manual acks"]
        SB["sandbox containers<br/>no network · read-only root<br/>tmpfs · pids/mem/cpu caps"]
    end

    subgraph Infra["Infrastructure"]
        PG[("PostgreSQL<br/>database per service")]
        RD[("Redis<br/>rate limit · ZSET standings<br/>pub/sub fan-out · stream tokens")]
        MQ[["RabbitMQ<br/>execution (priority) · results<br/>notifications · DLQs"]]
        MO[("MinIO<br/>versioned test sets")]
    end

    Client -->|HTTPS| GW
    GW --> US
    GW --> AS
    GW --> PS
    GW --> SS
    GW --> CS
    GW --> LS
    GW -->|long-lived SSE| NS
    SS -->|outbox publish| MQ
    MQ -->|execution-queue| JW
    JW -->|spawn per run| SB
    JW -->|results-queue| MQ
    MQ -->|verdicts| SS
    MQ -->|contest verdict events| LS
    MQ -->|notifications-queue| NS
    JW -->|fetch test cases| MO
    PS -->|upload test sets| MO
    LS -->|ZSET + throttle| RD
    NS -->|subscribe sse:*| RD
    GW -->|token bucket| RD
    AS -->|stream tokens| RD
    SS -->|Feign: contest window check| CS
    SS -->|Feign: problem metadata| PS
    US --> PG
    AS --> PG
    PS --> PG
    SS --> PG
    CS --> PG
    LS --> PG
    NS --> PG
```

Notes:
- All client traffic goes through the gateway. Services never expose public ports in prod;
  locally they publish ports for debugging only.
- **One SSE edge**: notification-service hosts all three SSE endpoints (submission progress,
  user notifications, contest standings). SSE auth/resume/heartbeat/fan-out machinery exists
  once, in one service. leaderboard-service computes standings and publishes throttled updates
  to Redis; it does not hold client connections. (ADR-03)
- judge-worker is not a web service: it is a RabbitMQ consumer that spawns sibling Docker
  containers via the Docker API. No DB, no HTTP server (only actuator health for probes).

## 2. Submit → judge → verdict → SSE → leaderboard sequence

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant G as Gateway
    participant A as auth-service
    participant S as submission-service
    participant DB as submissions DB
    participant Q as RabbitMQ
    participant W as judge-worker
    participant B as Sandbox
    participant L as leaderboard-service
    participant N as notification-service
    participant R as Redis pub/sub

    C->>G: POST /api/submissions (JWT, Idempotency-Key)
    G->>S: route (userId extracted from JWT)
    S->>S: contest entry? Feign check window/registration (strong consistency)
    S->>DB: one tx: INSERT submission (PENDING) + INSERT outbox row
    S-->>C: 202 Accepted {submissionId, status PENDING}

    C->>G: POST /api/auth/stream-token (JWT)
    G->>A: issue single-use token (Redis SETEX 30s, bound to userId)
    A-->>C: {streamToken}
    C->>G: GET /api/submissions/{id}/events?token=… (EventSource)
    G->>N: SSE route (no buffering, long idle timeout)
    N->>N: GETDEL token, ownership check, register emitter, send retry + snapshot

    Note over S,Q: outbox poller (SKIP LOCKED) publishes ExecutionJob
    Q->>W: deliver from priority execution-queue (manual ack)
    W->>Q: VerdictResult(RUNNING)
    Q->>S: apply RUNNING (idempotent state machine) + outbox notification
    S->>Q: NotificationEvent via outbox
    Q->>N: consume
    N->>R: PUBLISH sse:submission:{id} + sse:user:{userId}
    R-->>N: every instance receives
    N-->>C: event: status {RUNNING}

    W->>B: compile once (isolated container)
    loop each test until first failure
        W->>B: run (fresh container, no-net, ro-root, tmpfs, caps)
        B-->>W: exit code, wall/CPU time, memory, capped output
    end
    W->>Q: VerdictResult(final) + ack job
    Q->>S: apply verdict (only if not already final) + outbox rows
    S->>Q: NotificationEvent + (contest only) LeaderboardUpdate via outbox
    Q->>N: NotificationEvent
    N->>R: PUBLISH sse:submission:{id} + sse:user:{userId}
    N-->>C: event: verdict {AC | WA | TLE | …} then close stream
    Q->>L: LeaderboardUpdate
    L->>L: idempotent apply, update Redis ZSET + Postgres mirror
    L->>R: PUBLISH sse:contest:{id} (coalesced, ≤1/sec)
    N-->>C: event: standings {rows, version, frozen}
```

Failure paths:
- Worker crash mid-job: unacked message redelivers to another worker; verdict apply is
  idempotent, so double execution is safe (at-least-once + idempotent consumer).
- Sandbox/system failure: verdict `SYSTEM_ERROR`, job retried up to 3 attempts with backoff,
  then parked in `execution-dlq` with a replay tool. Never surfaced as WA.
- Client disconnect: emitter cleaned up; on reconnect `Last-Event-ID` replays missed events
  from the DB (keyset by seq), then re-joins live fan-out.
- Queue full (`x-max-length`): publish rejected → submission marked `REJECTED` with a clear
  error; per-user cooldown and gateway rate limiting are the first line of defense.

## 3. Data model per service

Database-per-service. Locally one Postgres container hosts one logical DB per service
(boring, resource-friendly; prod = separate instances). No cross-service joins; cross-service
reads go through Feign or replicated events.

### user-service (`users_db`)
| table | columns |
|---|---|
| users | id (uuid pk), email (unique), username (unique), password_hash (BCrypt), role (USER/ADMIN), email_verified (bool), created_at, updated_at |
| user_tokens | id, user_id fk, purpose (EMAIL_VERIFY / PASSWORD_RESET), token_hash, expires_at, used_at |

`[CUT, approved]` No SMTP/mailpit. Verification/reset tokens are generated and stored normally,
but "delivery" is a dev-mode log line + a dev-only endpoint returning the token. The flow
(token hash, expiry, single use) is real and interview-defensible; the transport is stubbed.

### auth-service (`auth_db`)
| table | columns |
|---|---|
| refresh_tokens | id, user_id, token_hash (sha-256), family_id, expires_at, revoked_at, replaced_by_id, created_at |

Access JWT: HS256 (Nimbus), 15 min TTL, claims `sub`, `role`, `jti`. Refresh: opaque random
token, 30 days, **rotation with reuse detection** (presenting a rotated token revokes the
family). Stream tokens live only in Redis (`sse:token:{sha256}` → userId, TTL 30s, GETDEL).

### problem-service (`problems_db`)
| table | columns |
|---|---|
| problems | id, slug (unique), title, statement_md, difficulty (EASY/MEDIUM/HARD), time_limit_ms, memory_limit_kb, published (bool), created_by, created_at, updated_at |
| tags | id, name (unique) |
| problem_tags | problem_id, tag_id (composite pk) |
| test_sets | id, problem_id, version, storage_prefix, num_tests, checksum, active (bool), created_at |
| test_cases | id, test_set_id, ordinal, input_key, output_key, input_sha256, output_sha256, is_sample |

Test bytes live in MinIO (`problems/{problemId}/v{n}/{ordinal}.in|.out`); Postgres holds
metadata only. A problem points at exactly one **active** test set; re-uploading creates a new
version (old submissions keep judging against the set they were submitted with — the job
payload pins `testSetId`). `[CUT, approved]` custom checkers/special judge: comparison modes
are `EXACT` and `TOKEN` only; checker column reserved but unused.

### submission-service (`submissions_db`)
| table | columns |
|---|---|
| submissions | id (uuid pk), user_id, problem_id, contest_id (null = practice), language, code (text, ≤64KB), status (PENDING default), execution_time_ms, memory_used_kb, error_message, idempotency_key, test_set_id, created_at, updated_at — **unique(user_id, idempotency_key)** |
| submission_events | id, submission_id, seq (per-submission monotonic), status, detail (jsonb), created_at — unique(submission_id, seq) |
| outbox | id, aggregate_type, routing_key, payload (jsonb), created_at, published_at (null = pending) |

Status machine: `PENDING → RUNNING → {AC, WA, TLE, MLE, RE, CE, PE, SYSTEM_ERROR}` (+ `REJECTED`
pre-queue). `submission_events` is the SSE replay log (Last-Event-ID = seq).

### contest-service (`contests_db`)
| table | columns |
|---|---|
| contests | id, name, start_time, end_time, freeze_minutes, status (SCHEDULED/RUNNING/FINISHED), created_at |
| contest_registrations | contest_id, user_id, registered_at (composite pk) |
| contest_problems | contest_id, problem_id, label (A/B/C…), ordinal (composite pk contest_id+problem_id) |

ICPC scoring computed by leaderboard-service: rank by solves desc, penalty asc;
penalty = Σ(solve time minutes from contest start) + 20 × wrong attempts before first AC on
solved problems. Standings freeze in the last `freeze_minutes` (updates still recorded, not
broadcast; unfreeze recomputes).

### leaderboard-service (`leaderboard_db`)
| table | columns |
|---|---|
| processed_events | event_id (pk), processed_at — consumer idempotency ledger |
| standings | contest_id, user_id, solved, penalty_minutes, per_problem (jsonb: attempts, solved, solve_minute), updated_at (composite pk) |

Redis is the serving layer: `lb:{contestId}` ZSET, score = `solved * 10^9 − penalty_minutes`
(single double encodes both ranking keys). Postgres `standings` is the durable mirror;
**rebuild** = wipe ZSET, replay from `standings` (or full recompute from submission-service
history endpoint after data loss).

### notification-service (`notifications_db`)
| table | columns |
|---|---|
| notifications | id, user_id, seq (per-user monotonic), type (VERDICT_READY / CONTEST_START / …), payload (jsonb), read_at, created_at — unique(user_id, seq) |

Doubles as the polling fallback source and the Last-Event-ID replay log for the user stream.

### judge-worker
Stateless. No database. Language registry is config (`languages.yml`): compile cmd, run cmd,
time/memory multipliers, image tag.

## 4. REST API contracts

All responses wrapped: `ApiResponse<T> = { success, data, error: {code, message}, traceId }`.
All routes behind gateway at `/api/**`; gateway strips nothing, services own their full path.
JWT via `Authorization: Bearer`; gateway validates and forwards `X-User-Id` / `X-User-Role`
(services trust only these headers from the gateway network).

### auth-service
| method | path | auth | notes |
|---|---|---|---|
| POST | /api/auth/login | public | {email, password} → {accessToken, refreshToken, expiresIn} |
| POST | /api/auth/refresh | public | {refreshToken} → rotated pair; reuse → family revoked |
| POST | /api/auth/logout | JWT | revokes refresh family |
| POST | /api/auth/stream-token | JWT | → {streamToken, expiresIn: 30}; single-use, Redis-backed |

### user-service
| method | path | auth | notes |
|---|---|---|---|
| POST | /api/users/register | public | {email, username, password} → 201; BCrypt cost 12 |
| POST | /api/users/verify-email | public | {token} |
| POST | /api/users/password-reset/request | public | {email} → always 202 (no user enumeration) |
| POST | /api/users/password-reset/confirm | public | {token, newPassword} |
| GET | /api/users/me | JWT | profile |
| PATCH | /api/users/me | JWT | username only |

### problem-service
| method | path | auth | notes |
|---|---|---|---|
| GET | /api/problems | public | ?tag=&difficulty=&page=&size= ; cache-aside Redis TTL 5min |
| GET | /api/problems/{slug} | public | statement + samples + limits; cached, invalidated on edit |
| POST | /api/problems | ADMIN | create |
| PUT | /api/problems/{id} | ADMIN | edit metadata; invalidates cache |
| POST | /api/problems/{id}/test-sets | ADMIN | multipart zip of .in/.out pairs → new version in MinIO |
| GET | /api/problems/{id}/test-sets | ADMIN | version history |

### submission-service
| method | path | auth | notes |
|---|---|---|---|
| POST | /api/submissions | JWT | header `Idempotency-Key` required; {problemId, language, code, contestId?}; contest path validates window via Feign (fail-closed); 202 {submissionId, status}; duplicate key → 200 with original row |
| GET | /api/submissions/{id} | JWT | owner or ADMIN; polling fallback for verdict |
| GET | /api/submissions | JWT | ?problemId=&contestId=&status=&page= ; own history (ADMIN: any user) |

### contest-service
| method | path | auth | notes |
|---|---|---|---|
| GET | /api/contests | public | list with status |
| GET | /api/contests/{id} | public | details + problem labels (statements hidden until start for non-registrants) |
| POST | /api/contests/{id}/register | JWT | idempotent |
| POST | /api/contests | ADMIN | create with problem set |
| GET | /api/contests/{id}/standings | public | paged snapshot from leaderboard-service (Feign), polling fallback |

### leaderboard-service (internal-ish, read-only public)
| method | path | auth | notes |
|---|---|---|---|
| GET | /api/contests/{id}/standings/live | public | current Redis snapshot + version + frozen flag |
| POST | /api/internal/leaderboard/{id}/rebuild | ADMIN | recompute from mirror/submission history |

### notification-service
| method | path | auth | notes |
|---|---|---|---|
| GET | /api/users/me/notifications | JWT | ?afterSeq=&limit= polling fallback |
| POST | /api/users/me/notifications/{id}/read | JWT | mark read |

## 5. SSE contracts

Transport: Spring MVC `SseEmitter` (servlet stack everywhere except the gateway; see ADR-01).
Common SSE support module in `common` (emitter registry, heartbeat scheduler, resume logic).

### Auth flow (EventSource cannot set headers)
1. Client (already holding JWT) → `POST /api/auth/stream-token` → single-use token,
   Redis `SETEX sse:token:{sha256(token)} 30 {userId, scope}`.
2. `new EventSource(url + "?token=…")`. Gateway routes SSE paths without JWT check
   (token is the credential); notification-service does `GETDEL` (atomic single use),
   checks scope/ownership, registers emitter.
3. Token never appears in logs (redacted); URL tokens are short-lived and single-use, so
   leakage via history/proxy logs is bounded. Alternative (HttpOnly cookie) rejected:
   CSRF surface + cross-origin cookie friction in local dev (ADR-02).

### Endpoints and events
| endpoint | events | id / resume | close policy |
|---|---|---|---|
| GET /api/submissions/{id}/events | `status` {submissionId, status, seq, executionTimeMs?, memoryUsedKb?, errorMessage?}, final event `verdict` {…same, final: true} | id = submission_events.seq; Last-Event-ID → keyset replay from DB, then live | server closes after final verdict; snapshot-on-connect if already final |
| GET /api/users/me/events | `notification` {id, seq, type, payload, occurredAt} | id = notifications.seq per user; replay from DB | stays open; client closes on logout |
| GET /api/contests/{id}/standings/stream | `standings` {contestId, version, frozen, rows: [{rank, userId, username, solved, penaltyMinutes, perProblem}]}, `freeze` / `unfreeze` markers | id = standings version; resume = fresh snapshot (standings are state, not a log) | closes at contest end + grace |

All streams: `retry: 3000` on connect, heartbeat comment (`:hb`) every 15s, emitter cleanup on
timeout/error/completion, cap 5 concurrent emitters per user (oldest evicted with a `bye` event).

### Fan-out and throttling
- Publishers `PUBLISH sse:submission:{id}` / `sse:user:{userId}` / `sse:contest:{id}`.
- Every notification-service instance pattern-subscribes `sse:*` and delivers to its own
  local emitters only. Pub/sub is at-most-once; **DB replay covers any gap**, so no Streams
  needed (ADR-04).
- Standings updates coalesced per contest to ≤1/sec (dirty flag + scheduled flush).
- Slow clients: emitter send timeout → disconnect; client reconnects and resumes by id.

### Gateway / infra for long-lived streams
- Spring Cloud Gateway (Netty) streams responses by default — no buffering; per-route
  `response-timeout` disabled/extended for SSE routes, idle timeout ≥ 60s (> heartbeat 15s).
- HTTP/1.1 browsers cap ~6 connections/host: a tab uses at most 2 SSE streams (user + one
  context stream); document HTTP/2 at the edge as the scale answer.
- Ingress/LB (cloud): idle timeout ≥ 60s, no response buffering (nginx:
  `proxy_buffering off; proxy_read_timeout 3600s;`).

## 6. Message schemas (JSON converter, manual acks, persistent delivery)

Topology: `execution-exchange` (direct) → `execution-queue` (durable, `x-max-priority: 10`,
message TTL 10 min, `x-max-length: 10000`, DLX → `execution-dlq`).
`[DEVIATION, approved]` One priority queue instead of separate contest/practice queues:
contest jobs priority 10, practice 0 — true ordering under load, one consumer pool (ADR-05).
`results-exchange` → `results-queue` (submission-service) and `leaderboard-queue`
(leaderboard-service, contest verdicts only). `notifications-exchange` →
`notifications-queue` (notification-service). All queues DLQ'd.

```jsonc
// ExecutionJob  (submission-service outbox → execution-queue)
{
  "jobId": "uuid",            // == submissionId, idempotency key for workers
  "submissionId": "uuid", "userId": "uuid", "problemId": "uuid",
  "contestId": "uuid|null", "language": "CPP17|JAVA17|PYTHON3",
  "code": "string ≤64KB",
  "testSetId": "uuid", "storagePrefix": "problems/{id}/v{n}",
  "timeLimitMs": 2000, "memoryLimitKb": 262144,
  "priority": 10, "attempt": 1, "traceId": "string", "enqueuedAt": "ISO-8601"
}

// VerdictResult  (judge-worker → results-exchange; also RUNNING progress)
{
  "jobId": "uuid", "submissionId": "uuid",
  "status": "RUNNING|AC|WA|TLE|MLE|RE|CE|PE|SYSTEM_ERROR",
  "executionTimeMs": 123, "memoryUsedKb": 45678,
  "failedTestIndex": 7, "errorMessage": "string|null",
  "perTest": [{"index":1,"timeMs":12,"memoryKb":4096,"verdict":"AC"}],
  "workerId": "string", "attempt": 1, "traceId": "string", "finishedAt": "ISO-8601"
}

// NotificationEvent  (submission/contest outbox → notifications-queue)
{
  "eventId": "uuid", "userId": "uuid",
  "type": "VERDICT_READY|CONTEST_START",
  "payload": { "submissionId": "uuid", "problemId": "uuid", "status": "AC" },
  "occurredAt": "ISO-8601", "traceId": "string"
}

// LeaderboardUpdate  (submission outbox → leaderboard-queue, contest submissions only)
{
  "eventId": "uuid", "contestId": "uuid", "userId": "uuid", "problemId": "uuid",
  "accepted": true, "attemptNumber": 3, "submittedAt": "ISO-8601", "traceId": "string"
}
```

Consumers are idempotent: workers dedupe by jobId (in-flight set + verdict-already-final
check), submission-service applies verdicts only via the status state machine,
leaderboard/notification consumers use `processed_events` / unique seq constraints.

## 7. Judge / sandbox design

- Worker = Spring Boot app, `SimpleMessageListenerContainer` manual acks, prefetch 1
  (one job per worker at a time; scale by adding workers, not threads — CPU-bound sandboxing).
- Docker access: worker mounts `/var/run/docker.sock`, uses docker-java to spawn **sibling
  containers**. Threat-model note: socket access is root-equivalent on the host; acceptable
  for a local/portfolio deployment, prod answer = dedicated judge hosts or rootless
  Docker/sysbox (ADR-07).
- Per submission: one compile container (Java/C++), artifact kept on a per-job tmpfs volume;
  one run container **per test case**, stopped at first non-AC (configurable).
- Run container hardening: `--network none`, `--read-only`, `--tmpfs /work:rw,noexec,nosuid,size=64m`
  (exec needed for compiled binaries → work mounted rw, rootfs ro), `--memory` + `--memory-swap`
  equal (no swap), `--cpus` quota, `--pids-limit 64`, `--cap-drop ALL`,
  `--security-opt no-new-privileges`, custom seccomp profile, non-root uid 10001,
  output read capped at 1MB then kill (PE/output flood), wall-clock watchdog in worker
  (CPU time via `/usr/bin/time -v` inside wrapper), container removed after each run.
- Threat model → mitigation: fork bomb → pids-limit; memory bomb → memory cgroup (MLE);
  infinite loop → CPU quota + wall watchdog (TLE); network exfil → network none;
  host file read → read-only rootfs + no host mounts except the job volume;
  output flood → capped pipe + fsize ulimit; container escape → cap-drop, seccomp,
  no-new-privileges, non-root (defense in depth, not a guarantee — stated honestly).
- Language registry (`languages.yml`): image, compile cmd, run cmd, time/memory multipliers
  (Java ×3 time, ×2 memory), source filename. Adding a language = one config entry + image.
- `[CUT, approved]` Warm container pool: images pre-pulled at worker startup instead;
  cold-start measured and reported in Phase 9. Warm pool documented as future work.
- Verdict mapping: exit 0 + output match → AC; mismatch → WA (EXACT or TOKEN mode);
  wall/CPU over limit → TLE; OOM kill (exit 137) → MLE; other nonzero → RE; compile fail → CE;
  output-limit breach → PE; infra failure → SYSTEM_ERROR (retry ≤3, then DLQ; never WA).

## 8. Repo / module layout

```
judge-parent/
├── pom.xml                      # parent: Java 17, Spring Boot 3 BOM, module list
├── common/                      # ApiResponse, exceptions + handler base, enums (SubmissionStatus,
│                                #   Language, Role), JWT utils (Nimbus), message POJOs, SSE support
├── api-gateway/
├── user-service/
├── auth-service/
├── problem-service/
├── submission-service/
├── judge-worker/
├── contest-service/
├── leaderboard-service/
├── notification-service/
├── docker/
│   ├── docker-compose.yml       # infra + all services; worker scale-out via --scale judge-worker=N
│   ├── seccomp-judge.json
│   └── images/                  # Dockerfile per service + judge language images (cpp17, java17, py3)
├── docs/                        # this file, adr.md, interview prep, load-test write-up
├── loadtest/                    # k6 scripts (Phase 9)
└── .github/workflows/ci.yml
```

Package root: `com.onlinejudge` (e.g. `com.onlinejudge.submission`, `com.onlinejudge.common`).
Each service: `api/` (controllers + DTOs), `service/`, `domain/` (entities), `repo/`,
`config/`, `messaging/` where applicable. Flyway migrations in `src/main/resources/db/migration`.

Local ports: gateway 8080; user 8081, auth 8082, problem 8083, submission 8084, contest 8085,
leaderboard 8086, notification 8087. Infra: Postgres 5432, Redis 6379, RabbitMQ 5672/15672,
MinIO 9000/9001, Prometheus 9090, Grafana 3000. (Remap if they collide with UPLINK/Relay
containers on the same Docker host.)

## 9. Consistency, scaling, ops (summary)

- **Strong consistency where money would be**: idempotent submit dedup (unique constraint),
  contest window/registration check (sync Feign, fail-closed with circuit breaker), auth.
- **Eventual consistency accepted**: leaderboard standings, notification delivery, history
  lists — all converge via outbox + at-least-once + idempotent consumers.
- Outbox poller: `SELECT … FOR UPDATE SKIP LOCKED` batch, publish with confirms, mark
  published; crash-safe (row stays unpublished → retried).
- Feign + Resilience4j: 2s timeout, 2 retries on idempotent GETs only, circuit breaker with
  fallback (problem cache stale-while-revalidate; contest check fails closed).
- Autoscale story: workers are stateless; queue depth is the signal. Locally demonstrated
  with `docker compose up --scale judge-worker=N`; prod design = KEDA ScaledObject on
  RabbitMQ queue length. `[CUT, approved]` No K8s/KEDA deployment in this repo — Compose +
  documented design (ADR-13).
- Graceful shutdown: workers stop consuming, finish in-flight job (bounded wait), nack/requeue
  on forced stop; SSE instances send `bye` + close emitters so clients reconnect elsewhere.
- Observability: JSON logs with traceId propagated HTTP→RabbitMQ headers→worker;
  Micrometer/Prometheus metrics (submissions/sec, queue depth, judge p50/p95/p99 histograms,
  verdict distribution, active SSE emitters, events/sec); Grafana dashboard.
  `[CUT, approved]` OTel tracing backend (Tempo/Jaeger) — correlation-ID logs + metrics only;
  OTel API wiring can be added later without code changes (ADR-12).
- Testing: unit + Testcontainers (Postgres/RabbitMQ/Redis) per service; sandbox abuse suite
  (fork bomb, memory hog, network call, file read, output flood); SSE suite (delivery, resume,
  heartbeat, cross-instance fan-out, cleanup); k6 load test with write-up (Phase 9).

## 10. Phase plan (exit gates)

| phase | scope | exit gate (measured, not claimed) |
|---|---|---|
| 1 | common + user + auth | register/login/refresh/rotate/revoke pass against real Postgres+Redis |
| 2 | problem + MinIO test sets | upload zip → versioned set → fetch samples, checksums verified |
| 3 | submission + topology + outbox | kill service between DB write and publish → row still gets queued |
| 4 | judge-worker + sandbox | all verdicts produced correctly; abuse suite contained |
| 5 | contest + leaderboard | ICPC scoring verified vs hand-computed fixture; rebuild works |
| 6 | notification + SSE | resume after disconnect, cross-instance fan-out, heartbeat observed |
| 7 | gateway + rate limit + resilience | 429 under flood; breaker opens on dependency kill |
| 8 | observability + CI/CD | Grafana panels live; CI green |
| 9 | k6 + tuning + README | sustained-rate run with p95 + breakpoint write-up; resume bullets |
