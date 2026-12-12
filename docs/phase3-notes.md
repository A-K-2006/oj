# Phase 3 — submission-service + RabbitMQ topology + transactional outbox

## What was built

```
submission-service/                  # com.onlinejudge.submission  (port 8084, submissions_db)
├── domain/                          # Submission, SubmissionEvent (seq replay log), OutboxEntry
├── repo/                            # incl. native FOR UPDATE SKIP LOCKED outbox claim
├── service/
│   ├── SubmissionService            # idempotent submit (dedup → cooldown → Feign → one tx:
│   │                                # submission + PENDING event + ExecutionJob outbox row),
│   │                                # owner-or-ADMIN detail, filtered history
│   ├── VerdictService               # status state machine, event append, final → notification
│   │                                # (+ leaderboard update for contest submissions) via outbox
│   ├── OutboxPoller                 # 250ms, batch 50, SKIP LOCKED, publisher confirms,
│   │                                # nack/return → submission REJECTED; broker down → retry
│   ├── SubmitCooldown               # Redis INCR+EXPIRE, 1 submit / 5s / user, fail-open
│   ├── EventLog / OutboxWriter      # shared append helpers
├── messaging/ResultConsumer         # results-queue, manual acks, poison → DLQ
├── client/                          # ProblemClient (metadata, fail-closed 503),
│                                    # ContestClient (window check, fail-closed 503)
├── config/RabbitConfig              # full topology (below), JSON converter
└── db/migration/V1__init.sql        # submissions (unique user+idempotency_key),
                                     # submission_events (unique submission+seq), outbox

common/ (additions)                  # SubmissionStatus (+allowsTransitionTo), Language,
                                     # ExecutionJob/VerdictResult/NotificationEvent/LeaderboardUpdate,
                                     # RabbitNames, RateLimitedException (429),
                                     # InternalProblemMetadata (+published, also in problem-service)
docker/                              # + rabbitmq:3.13-management (5672/15672), + submission-service
scripts/verify-phase3.sh             # live exit gate incl. the kill-between-write-and-publish probe
```

Topology (ADR-05/06): `execution-exchange` (direct) → `execution-queue` (durable,
`x-max-priority: 10`, TTL 10 min, `x-max-length: 10000`, `x-overflow: reject-publish`,
DLX → `execution-dlq`). `results-exchange` (topic): `verdict.*` → `results-queue`
(submission-service), `leaderboard.update` → `leaderboard-queue`. `notifications-exchange`
(direct) → `notifications-queue`. Every queue has a DLQ. Contest jobs priority 10, practice 0.
Persistent delivery, JSON converter, manual acks, publisher confirms + mandatory returns.

## How to run

```bash
cd judge-parent/docker
docker compose up --build -d        # + rabbitmq + submission-service
curl localhost:8084/actuator/health # {"status":"UP"}
# RabbitMQ management UI: http://localhost:15672 (judge/judge)
```

Same stale-volume gotcha as Phase 2: on a pre-existing pgdata volume,
`docker exec docker-postgres-1 psql -U judge -d postgres -c "CREATE DATABASE submissions_db"`.

## How to verify

```bash
mvn verify                        # 42 tests incl. real Postgres + Redis + RabbitMQ containers
bash scripts/verify-phase3.sh     # live exit gate (32 checks)
bash scripts/verify-phase1.sh && bash scripts/verify-phase2.sh   # regressions
```

The Phase 3 gate asserts: submit 202/PENDING with testSetId pinned, missing key 400,
idempotent replay 200 + same id, cooldown 429, owner/stranger/anonymous access (200/404/401),
history filters, contest fail-closed 503, unknown problem 404, job in execution-queue with
priority 0 — then the **crash probe**: stop RabbitMQ → submit (202, outbox row committed
unpublished, verified via SQL) → `docker kill` submission-service → restart it → start
RabbitMQ → row published and job present in execution-queue. Finally a worker stand-in
publishes RUNNING then AC via the management API: status transitions applied, metrics
recorded, event log exactly `PENDING,RUNNING,AC`, VERDICT_READY notification queued.

## Measured results (2026-12-01)

- `mvn verify`: **42 tests, 0 failures** — common 9 (5 JWT + 4 state machine), user 5,
  auth 7, problem 10, submission 11 (9 flow + 2 outbox-recovery, all against real
  Postgres/Redis/RabbitMQ containers). BUILD SUCCESS, 2:06 min.
- Live Phase 3 gate: **32 passed, 0 failed** — including the full crash probe.
- Phase 1 regression: **22/22**. Phase 2 regression: **25/25**.
- submission-service runs as non-root uid 10001 (same multi-stage Dockerfile pattern).

## Fixes made along the way (environment/test, not product)

- **httpclient5 auto-retries 503 responses even for POST.** The fail-closed 503 tests
  silently sent each request twice; the invisible retry hit the submit cooldown and the
  assertion saw 429. Diagnosed by printing thread names in the cooldown (two Tomcat exec
  threads for one test call). Fix: `disableAutomaticRetries()` on the test client. curl
  (gate scripts) doesn't auto-retry. Recorded in dev-environment memory.
- **Mockito re-stub trap:** `when(mock.problem(any())).thenReturn(…)` on a mock already
  stubbed `thenThrow` invokes the throwing stub during stubbing. Use `doReturn/doThrow`.
- **Test isolation:** unconsumed jobs from earlier tests leaked into later queue
  assertions; `@BeforeEach` drains execution/notifications/leaderboard queues.
- **Rollback-only transaction trap (product design fix):** catching
  `DataIntegrityViolationException` inside `@Transactional submit` would commit-fail with
  `UnexpectedRollbackException`. Submit now runs its writes in an explicit
  `TransactionTemplate`; the constraint-race loser reads the winner in a fresh tx. Bonus:
  Feign calls no longer hold a DB connection.
- Gate script: the unknown-problem check reused a user inside the cooldown window → 429;
  uses a fresh user now. Application class needed `@ConfigurationPropertiesScan` over
  `com.onlinejudge` (common's properties/filters), matching the other services.

## Deliberate simplifications (honest list)

- **Contest submissions fail closed with 503 until Phase 5.** ContestClient exists and is
  called; contest-service doesn't exist yet, so any contestId submit is rejected. This is
  the spec'd fail-closed behavior, not a stub — Phase 5 plugs in the real window check.
- **At-least-once, not exactly-once.** A crash between broker confirm and `published_at`
  commit republishes the row; consumers dedupe (worker jobId, verdict state machine,
  unique seq). The alternative (mark-then-publish) loses messages — strictly worse.
- **Publish rejection → REJECTED, no retry.** Confirm nack (queue full via
  `reject-publish`) or mandatory return (unroutable) marks the submission REJECTED with a
  clear error, per spec. Transient broker unavailability is different: the row stays
  unpublished and the poller retries. `x-overflow: reject-publish` matters — the default
  `drop-head` would silently discard old jobs instead of rejecting new ones.
- **Poison verdicts park in results-dlq** (manual nack, no requeue). A replay tool is
  future work; transient DB errors during verdict apply also park — acceptable at this
  scale, flagged.
- Event seq is `MAX(seq)+1` per submission; the unique constraint is the backstop against
  concurrent appends. In practice one worker emits ordered verdicts per submission.
- Cooldown fails open if Redis is down (abuse mitigation, not a correctness invariant);
  the gateway rate limit in Phase 7 is the second line.
- No SSE endpoint yet — `submission_events` is being written as the Phase 6 replay log
  (Last-Event-ID = seq); verdicts are pollable via GET meanwhile.
- Topology interpretation: the architecture's message-schema comment says LeaderboardUpdate
  flows from the submission outbox, so `leaderboard-queue` binds `leaderboard.update` on
  results-exchange (not raw worker verdicts). The worker never talks to leaderboard directly.

## Interview notes — 5 likely questions

**1. Why a transactional outbox instead of publishing after the DB commit?**
That's the dual-write problem: commit succeeds, process dies before `basicPublish` → a
PENDING submission with no job, stuck forever. The outbox makes the message part of the
same local transaction as the state change — either both exist or neither does. A poller
(`FOR UPDATE SKIP LOCKED`, 250ms) publishes with confirms and marks rows published. The
residual failure window moved: crash *after* confirm *before* mark → republish →
at-least-once delivery, which idempotent consumers absorb. You can't get exactly-once
across two systems without distributed transactions; you can get atomic intent +
idempotent effect, which is what this is. Phase 1's password-reset Feign call was the same
bug in miniature — this phase is the fix.

**2. Walk me through the crash probe — what exactly survives, and why?**
Broker stopped, then submit: the submission row, PENDING event, and outbox row commit in
one Postgres tx; the poller can't publish (connection refused) and leaves the row
unpublished. SIGKILL the service: nothing in-flight is lost because nothing in-flight
matters — the *intent* is durable. Restart: the poller is stateless, claims the pending
row again, broker is back, confirm arrives, row marked. The gate verifies each step
externally (SQL for row state, management API for queue contents), never trusting the
service's own logs. SKIP LOCKED is what makes this safe with multiple instances: two
pollers never claim the same row, and a crashed instance's locks vanish with its session.

**3. How does idempotent submit work, and what's the subtle transaction trap?**
`UNIQUE(user_id, idempotency_key)`: the first request inserts; a replay finds the row and
returns 200 with the original (dedup runs *before* the cooldown so retries aren't
rate-limited). Two concurrent requests with the same key both pass the lookup; one insert
wins, the loser catches `DataIntegrityViolationException`. The trap: inside a shared
`@Transactional`, that exception marks the tx rollback-only — catching it and returning
normally still fails at commit with `UnexpectedRollbackException`. Fix: the write block
runs in its own `TransactionTemplate`, so the loser's tx rolls back cleanly and it reads
the winner in a fresh one. The unique constraint, not the application check, is the
source of truth.

**4. Why one priority queue instead of separate contest/practice queues?**
Two queues with one consumer pool give no strict priority — workers drain both roughly
FIFO, and a contest job can sit behind practice jobs already fetched. RabbitMQ
`x-max-priority` orders messages *still in the queue*: contest (10) jumps ahead of
practice (0) under backlog. Costs, stated honestly: priority doesn't reorder in-flight
messages, and sustained contest load can starve practice — mitigated by the 10k queue cap
+ per-user cooldown, and acceptable for this product. One queue also means one consumer
pool to scale (Phase 4 `--scale judge-worker=N`) instead of two pools to balance.

**5. How are verdicts applied idempotently, and what happens to poison messages?**
The status enum is the state machine: PENDING → RUNNING → terminal, REJECTED pre-queue;
terminal states are frozen. `allowsTransitionTo` rejects duplicate finals and out-of-order
transitions, so at-least-once redelivery is a no-op — no dedup table needed for verdicts.
Each applied transition appends a `submission_events` row (unique submission+seq), which
doubles as the SSE replay log. Manual acks: ack only after the DB tx commits; a processing
exception nacks without requeue → results-dlq, so one poison message can't block the
queue. Infra failures surface as SYSTEM_ERROR (worker-side retry ≤3 then DLQ), never as
WA — a wrong verdict is worse than a slow one.
