# Architecture Decision Records — Online Judge

Format: decision / alternatives / trade-off accepted. **All decisions approved 2026-11-28**:
the five cuts (ADR-12…16), the priority-queue deviation (ADR-05), and the defaults batch
(ADR-17) were approved as proposed.

## ADR-01 — Servlet stack + SseEmitter for SSE
**Decision:** Spring MVC everywhere (except the gateway, which is Netty-based by framework
design); SSE via `SseEmitter`.
**Alternatives:** WebFlux `Flux<ServerSentEvent>`; WebSockets; long polling.
**Trade-off:** One reactive service mixed into a servlet stack adds cognitive load for no
benefit here — our load is I/O-light CRUD + queue consumers, not 10k concurrent handlers per
instance. SseEmitter uses async servlet (request thread released; sends happen on scheduler/
consumer threads). SSE vs WebSocket: push is strictly one-way, SSE is plain HTTP (works with
gateway auth, LBs, auto-reconnect + Last-Event-ID for free); WebSockets would add a protocol
upgrade path through the gateway and a custom reconnect/resume layer. Long polling wastes
requests and adds latency. Cost accepted: thread-per-send and manual emitter lifecycle
management (registry + cleanup + per-user cap).

## ADR-02 — Single-use stream token for SSE auth
**Decision:** `POST /api/auth/stream-token` (JWT-authed) issues a 30s single-use token stored
in Redis; EventSource passes it as `?token=`; server consumes with GETDEL.
**Alternatives:** HttpOnly cookie session for SSE; JWT in query param; ticket in URL fragment.
**Trade-off:** URL tokens can leak into logs/history — bounded by 30s TTL + single use +
scope binding + log redaction. Cookie approach avoids URL tokens but adds CSRF surface and
cross-origin cookie friction (gateway :8080 vs dev UI :5173). Reusing the access JWT in the
query string is worse: 15-min TTL, replayable, full API scope.

## ADR-03 — Single SSE edge in notification-service
**Decision:** All three SSE endpoints live in notification-service; leaderboard-service
publishes throttled updates to Redis instead of holding connections.
**Alternatives:** Each service hosts its own streams (spec's literal reading).
**Trade-off:** One place for auth/resume/heartbeat/fan-out/caps (built once, tested once);
cost: notification-service becomes a fan-in hotspot and a deploy dependency for all real-time
features — acceptable because it is stateless and horizontally scalable.

## ADR-04 — Redis pub/sub fan-out + DB keyset replay (not Redis Streams)
**Decision:** Live events via pattern-subscribe `sse:*`; missed events replayed from
`submission_events` / `notifications` by seq (Last-Event-ID). Standings resume = snapshot.
**Alternatives:** Redis Streams with consumer groups; Kafka for events.
**Trade-off:** Pub/sub is at-most-once (a disconnected instance misses messages), but the DB
is already the durable source of truth, so replay closes every gap without operating a second
log system. Streams would duplicate storage we already have. Kafka here would repeat Relay's
story and add ops weight for no requirement (no partitioning/replay-at-scale need).

## ADR-05 — One RabbitMQ priority queue [approved deviation from spec]
**Decision:** Single durable `execution-queue` with `x-max-priority: 10`; contest jobs
priority 10, practice 0. Spec said "higher-priority queue" for contests.
**Alternatives:** Two queues (contest/practice) with workers consuming both; weighted consumers.
**Trade-off:** Two queues give no strict priority — a worker pool drains both roughly FIFO,
and contest jobs can sit behind practice jobs already fetched. A priority queue gives real
ordering under backlog with one consumer pool. Cost: priority only applies to messages still
in the queue (not in-flight), and starvation of practice under sustained contest load —
mitigated by queue cap + cooldowns; documented honestly.

## ADR-06 — Transactional outbox + SKIP LOCKED poller
**Decision:** Submission row + outbox row in one local tx; poller publishes with confirms and
marks published. Same pattern for verdict → notification/leaderboard events.
**Alternatives:** Dual write (DB then publish); Debezium CDC; RabbitMQ transactions.
**Trade-off:** Dual write loses messages on crash between steps (a PENDING row with no job —
the exact bug the spec calls out). CDC is robust but adds Kafka Connect + connector ops for
one table. Poller adds ≤ poll-interval latency (250ms) and DB load — trivial at our scale,
and the pattern is a strong interview story (at-least-once + idempotent consumers downstream).

## ADR-07 — Docker sibling containers via Docker API (not nsjail/isolate)
**Decision:** judge-worker spawns hardened sibling containers (docker-java + mounted socket).
**Alternatives:** isolate/nsjail inside a privileged worker container; gVisor/runsc; Firecracker.
**Trade-off:** isolate is what Codeforces uses (cgroup v1 + setuid, faster cold start) but is
fiddly to build and explain; gVisor/Firecracker are heavier ops. Docker flags give a clean,
enumerable threat-model story (network none, ro-root, tmpfs, pids/mem/cpu caps, cap-drop,
seccomp, non-root). Costs accepted: docker socket = host-root-equivalent (dedicated judge
hosts in prod), ~100–300ms container cold start per test (pre-pulled images; warm pool is
future work), Docker Desktop/VM overhead on dev machines.

## ADR-08 — HS256 self-issued JWT (Nimbus), gateway validates with shared secret
**Decision:** auth-service signs HS256 (15 min); gateway + services share the secret via env.
**Alternatives:** RS256/ES256 with JWKS endpoint; opaque tokens + introspection.
**Trade-off:** Asymmetric keys shine when many independent parties verify without trusting
each other; here all verifiers are our own services in one trust domain, so a shared secret
is simpler and one fewer endpoint/rotation flow. Introspection adds a network hop per request
and a hard dependency on auth-service availability. Cost: secret rotation = coordinated
restart (documented); secret leak = full mint capability (mitigated: env-only, never in repo).

## ADR-09 — Database-per-service, sync Feign only where consistency demands it
**Decision:** One logical DB per service (one Postgres container locally); Feign for
problem-metadata and contest-window reads; everything else via events.
**Alternatives:** Shared DB; service-to-service DB reads; gRPC.
**Trade-off:** Contest window/registration must be strongly consistent at submit time →
sync call, fail-closed, circuit-broken. Problem metadata is cache-aside (TTL + invalidation),
so a problem-service outage degrades to stale cache, not failed submits. gRPC would add
proto tooling for two internal calls — not defensible at this scale.

## ADR-10 — Redis ZSET leaderboard, Postgres mirror, rebuildable
**Decision:** ZSET `lb:{contestId}`, score = solves×10^9 − penalty; durable mirror in
`standings` table; rebuild endpoint recomputes from mirror (or submission history).
**Alternatives:** Compute standings on read from SQL; Redis-only (no mirror).
**Trade-off:** SQL ORDER BY on every read is O(n log n) per viewer and melts under a live
contest; ZSET gives O(log n) updates and O(k) top-k reads. Redis-only loses standings on
eviction/restart — the mirror + processed-events ledger makes it rebuildable and consumers
idempotent. Score encoding caps penalty < 10^9 minutes (safe) — a double has 53-bit mantissa,
solves×10^9 stays exact for realistic contest sizes.

## ADR-11 — ICPC scoring in leaderboard-service from verdict events
**Decision:** leaderboard-service owns scoring rules; consumes LeaderboardUpdate events.
**Alternatives:** contest-service computes and pushes standings.
**Trade-off:** Keeps contest-service about windows/registration/sets (its consistency domain)
and makes scoring independently rebuildable/testable. Cost: scoring rules live away from the
contest entity — one more event contract to keep stable.

## ADR-12 — Correlation-ID logs + Micrometer metrics, no tracing backend [approved cut]
**Decision:** traceId in JSON logs propagated across HTTP and RabbitMQ headers; Prometheus
histograms for latency. Spec pinned "OpenTelemetry tracing".
**Alternatives:** Full OTel SDK + Tempo/Jaeger container.
**Trade-off:** A trace backend is another stateful component to run and explain; correlation
IDs + metrics answer the same debugging questions at this scale. OTel API can be layered on
later without changing propagation code. (Same cut approved on the previous project.)

## ADR-13 — Docker Compose deployment; autoscale documented, not deployed [approved cut]
**Decision:** Compose for local/dev; worker scale-out demonstrated with `--scale`; KEDA/K8s
manifests replaced by a written scaling design. Spec offered "Azure Container Apps or Kubernetes".
**Alternatives:** K8s + KEDA ScaledObject on queue depth; Azure Container Apps.
**Trade-off:** Cloud deploy costs money and K8s manifests can't be exercised meaningfully on
a laptop; the defensible interview artifact is the *design* (stateless workers, queue-depth
signal, prefetch 1, graceful drain) plus a measured local scale-out. Cost: no real autoscaler
demo — stated honestly in README.

## ADR-14 — Dev-mode email delivery [approved cut]
**Decision:** Real token flow (hash, expiry, single-use) but no SMTP/mailpit; dev endpoint
exposes the token. Alternatives: Mailpit container + Spring Mail. Trade-off: transport is
stubbed; every security-relevant part of the flow is real. No phase consumes actual email.

## ADR-15 — No custom checkers [approved cut]
**Decision:** EXACT + TOKEN comparison only. Spec marked special judge "optional".
**Trade-off:** Multi-valid-answer problems can't be authored; running untrusted checker code
would double the sandbox surface for a feature no phase needs.

## ADR-16 — Pre-pulled images, cold container per run [approved cut]
**Decision:** No warm pool; images pulled at worker startup; cold start measured in Phase 9.
**Alternatives:** Warm container pool with exec-into-running-container.
**Trade-off:** Warm pools cut latency but add lifecycle/leak complexity and weaken isolation
between runs (shared container state). Fresh container per test is the cleaner security story;
latency cost is measured and reported, not hidden.

## ADR-17 — Boring defaults allowlist (unpinned choices)
Spring Data JPA + Flyway · Nimbus JWT · BCrypt cost 12 · docker-java client ·
`com.onlinejudge` package root · repo at `~/projects/judge-parent` · one Postgres container
with per-service logical DBs · Redis-TIME Lua token bucket (SCG RequestRateLimiter) ·
per-user submit cooldown via Redis INCR+EXPIRE · outbox poller 250ms SKIP LOCKED ·
prefetch 1 per worker · JSON message converter, manual acks, persistent delivery ·
Testcontainers for integration tests · JUnit 5 + Mockito · k6 for load.

## ADR-18 — Phase 5 scoring & serving decisions [approved batch, 2026-12-01]
**Decision:** (a) `LeaderboardUpdate` gains an additive `status` field; the 20-minute wrong-attempt
penalty counts WA/TLE/MLE/RE/PE only — CE (standard ICPC rule) and SYSTEM_ERROR (infra fault,
not an attempt) are excluded; null status (older events) counts as wrong. (b) Rebuild wipes the
ZSET and replays from the Postgres `standings` mirror only; full recompute from submission
history is future work. (c) Minimal 1s-coalesced `PUBLISH sse:contest:{id}` (`{contestId, version,
frozen}`) built in Phase 5; notification-service consumes it in Phase 6. (d) Equal-score tiebreak
= userId ascending (no last-solve-time column). (e) Standings rows carry userId only; username
enrichment deferred to Phase 6. (f) Internal leaderboard paths live under `/internal/leaderboard/...`
(spec wrote `/api/internal/...`) so the existing `InternalSecretFilter` guards them; rebuild also
requires an ADMIN JWT. (g) Contest submission requires registration AND a running window;
status is derived from the clock on read (stored column lazily synced). (h) Freeze = mirror keeps
updating, ZSET writes skipped (ZSET *is* the frozen snapshot), `lb:dirty:{id}` marks pending
updates; first live read after contest end replays the mirror and bumps the version.
**Alternatives:** count-all-non-AC scoring (no schema change but wrong per ICPC norms); history
recompute endpoint on submission-service; defer all pub/sub to Phase 6; last-solve-time tiebreak.
**Trade-off:** mirror-only rebuild cannot recover from Postgres loss (mirror is the durable
source; Redis loss is the scenario that matters here). userId tiebreak is arbitrary but
deterministic and free. Contest timing is cached unboundedly in leaderboard-service — safe
because contest timing is immutable (no update endpoint exists).

## ADR-19 — Phase 6 SSE & notification decisions [approved batch, 2026-12-01]
**Decision:** (a) Live submission status feed rides the existing outbox: VerdictService emits
STATUS_UPDATE on RUNNING and enriched VERDICT_READY on final (payload gains seq + metrics);
REJECTED now notifies too (was a gap — the stream would have hung). STATUS_UPDATE is transient
(not persisted); only VERDICT_READY lands in the notifications table. (b) Stream tokens stay
userId-only (Phase 1 as-built); notification-service GETDELs `sse:token:{sha256}` and enforces
ownership per stream — identity comes ONLY from the token, never headers/Bearer on stream
endpoints (X-User-Id is spoofable on the host-mapped port). (c) CONTEST_START deferred (needs a
contest outbox + scheduler). (d) SSE machinery lives in notification-service, not common —
single SSE edge (ADR-03), no heartbeat scheduler in every service. (e) `notifications.id =
eventId` (PK = idempotency ledger); per-user seq = maxSeq+1 with 3× conflict-retry. (f)
`@RabbitListener(exclusive = true)`: exactly one instance consumes (auto-failover), keeping
per-user seq ordered; other instances get everything via Redis `sse:*` fan-out. (g) Consumer
parses raw Message bytes — the outbox poller's wire `__TypeId__` is LinkedHashMap, so a typed
listener parameter would fail conversion. (h) Username enrichment via batch `GET /internal/users?ids=`
+ 60s TTL cache (usernames are mutable); fallback `user-<shortId>` never blocks standings.
(i) Freeze/unfreeze/end boundaries emit no Redis message — the 15s heartbeat sweep detects
frozen-flag flips lazily, re-fetches the snapshot on a flip, and closes streams at end + 60s grace.
(j) Standings fetches run on a dedicated executor, never the Redis subscriber thread; one fetch
per message per instance, version-dedup per emitter. (k) Compose port range 8087-8088 so
`--scale notification-service=2` exercises cross-instance fan-out in the gate.
**Alternatives:** separate verdict.* queue for notification-service (new topology, no seq in
VerdictResult); scope-bound stream tokens (touches Phase 1); per-contest schedulers (leak risk);
common-module SSE support (instantiates machinery in every service).
**Trade-off:** exclusive consumption means one instance does the persist work (fine at this
scale; failover is automatic); pub/sub is at-most-once, so a missed publish is covered by DB
replay on reconnect, not by the bus (ADR-04). Replay-then-live race is closed by registering the
emitter before replay and deduping on seq under a per-emitter lock.
