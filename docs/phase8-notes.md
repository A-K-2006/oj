# Phase 8 — observability + CI/CD

## What was built

- **Structured JSON logs** — logstash-logback-encoder 7.4, `logback-spring.xml` shipped in the
  common jar so all 9 services log identically. Every line carries `traceId` (MDC): the servlet
  filter picks up `X-Trace-Id` (gateway generates/propagates it), and **all 4 AMQP consumers**
  (execution, results, leaderboard, notifications) restore it from the message payload before
  processing. Milestone logs at each pipeline hop — submit accepted → judged → verdict applied →
  notification stored — so one traceId greps the whole async pipeline.
- **Custom metrics** (Micrometer → Prometheus):
  - `judge.submissions` counter, `outcome=accepted|duplicate` (idempotency visibility)
  - `judge.execution` Timer with `language` + `verdict` tags, p50/p95/p99 **and** a percentile
    histogram (fleet-aggregatable quantiles)
  - `sse.events.delivered` counter per event kind, `sse.emitters.active` gauge
  - `gateway.requests` Timer with `status` tag — recorded in a GlobalFilter (order −300) whose
    `doFinally` also fires when the rate limiter short-circuits with 429, so rejected traffic is
    measured, not invisible
- **Prometheus** (:9090) scraping **10 targets** = 9 services' `/actuator/prometheus` +
  RabbitMQ's `rabbitmq_prometheus` plugin (:15692). `prometheus.return_per_object_metrics = true`
  in `docker/rabbitmq.conf` gives per-queue series (`queue="execution-queue"` depth panel).
- **Grafana** (:3000, anonymous Admin — dev-only) with provisioned datasource (uid `prometheus`)
  and an 8-panel dashboard (uid `judge-overview`): submissions/sec by outcome, execution-queue
  depth, judge p95, verdict distribution, active SSE emitters, SSE events/sec by kind, 429/sec,
  circuit-breaker open state.
- **CI** — `.github/workflows/ci.yml`: checkout → Temurin 17 + Maven cache → **build judge
  language images** (worker integration tests spawn real sandbox containers) → `mvn -B -ntp
  verify` → `docker compose build`.

## How to run

```bash
cd docker && docker compose up -d --build   # now includes prometheus + grafana
# Grafana: http://localhost:3000 (anonymous Admin, dev-only) → dashboard "Judge Overview"
# Prometheus: http://localhost:9090
```

## How to verify

```bash
mvn verify                        # 122 tests, Testcontainers (needs Docker)
bash scripts/verify-phase8.sh     # live exit gate, 36 checks
docker run --rm -v "$PWD":/repo -w /repo rhysd/actionlint:1.7.7   # workflow lint
```

## Results (measured 2026-12-11)

- Tests: **122/122** — common 10, user 6, auth 7, problem 10, submission 14, worker 23,
  contest 8, leaderboard 14, notification 11, gateway 19.
- Live gate: **36/36** — 10/10 scrape targets UP, provisioned datasource + dashboard, one
  traceId across HTTP→MQ→worker→verdict→notification in JSON logs, counters/timers increment
  on real traffic, all 8 panel queries answered through Grafana's datasource proxy, judge p95
  computable from the histogram (0.99 s measured), 429/s panel live under flood, stack 8/8.
- Regressions: gates 1–7 re-run live — **22/22 + 25/25 + 32/32 + 32/32 + 52/52 + 37/37 + 36/36**.
- **CI (clean-container equivalent, approved decision):** the repo has no git remote, so
  "CI green" was proven by running the exact workflow steps in a fresh
  `maven:3.9-eclipse-temurin-17` container (`--network host`, docker socket + host docker
  CLI/plugin mounts, source as a volume copy, separate m2 cache volume): actionlint exit 0,
  judge images built, `mvn verify` **122/122 BUILD SUCCESS**, `compose build` OK, container
  exit 0. Run twice — the second run covers the final tree including the sandbox-cleanup fix.
  **Not verified:** an actual GitHub-hosted Actions run (no remote to push to).

## Bugs the gates caught (real product fixes)

1. **judge-worker missing from the scrape config** — prometheus.yml listed 8 services but the
   stack has 9; the execution Timer never reached Prometheus and the p95 panel was empty.
   Added `judge-worker:8090`; gate now expects 10 targets.
2. **Gateway request metrics didn't exist** — the dashboard and gate referenced
   `gateway_requests_seconds_count` but no filter registered it. Wrote `MetricsGlobalFilter`
   (order −300, `doFinally` captures rate-limiter 429 short-circuits) + an integration test
   asserting both `status="200"` and `status="429"` series under a real flood.
3. **RabbitMQ per-queue series missing** — the prometheus plugin defaults to aggregates;
   enabled `return_per_object_metrics` so queue-depth panels work per queue.
4. **Sandbox cleanup leak on TLE** (gate 4 regression, 31/32): after the wall-time kill, the
   worker immediately force-removed the container; Docker returned 500 "did not receive an
   exit event" (kill is async), the single-attempt `remove()` gave up, and the container +
   work volume leaked. Fix: `kill()` now waits for the exit event (≤5 s) and `remove()`
   retries 5×200 ms. Worker 23/23, gate 4 re-run **32/32**.

## Gate-timing fixes (environment, not product — assertions not weakened)

- Notification-trace check polls ≤30 s: the verdict→notification hop rides the outbox poller
  and can lag the AC status the gate polls on.
- 429-rate check polls ≤120 s for scrape lag, and floods **twice**: on a fresh gateway the
  `status="429"` series first *appears* with the burst — `rate()` cannot measure a series
  appearing, only increments between two samples of an existing series.
- Target-UP check waits ≤120 s: the worker (8090, not in the 8-port health list) boots last.

## Environment lessons (this host)

- The CI container must not be named `judge-*`: the worker tests' cleanup assertion filters
  containers by the `/judge-` sandbox prefix and flagged the CI container itself
  (`judge-ci-run` → renamed `oj-ci-run`). First CI run failed 1/122 on this collision.
- Editing a bind-mounted file can leave the container reading the old inode (atomic-write
  rename): Prometheus kept the stale scrape config after SIGHUP; recreating the container
  fixed it.
- `set -e; cmd && echo OK` is **not** fail-fast — bash exempts non-final commands in an
  `&&` list, so the first CI run continued past BUILD FAILURE into compose build. Plain
  sequential commands under `set -e` fail correctly.
- 6.7 GB RAM host: sequential builds (`COMPOSE_PARALLEL_LIMIT=1`), app tier stopped during
  heavy test/CI runs, memory guard aborts below 300 MiB available. No OOM this session.

## Deliberate simplifications (honest list)

- ADR-12: correlation-ID JSON logs + metrics instead of an OTel tracing backend (another
  stateful component to run and explain; the propagation plumbing is the same).
- ADR-13: Compose deployment; K8s/KEDA replaced by a written scaling design + local
  `--scale` demo.
- Grafana anonymous Admin is dev-only convenience, not a production auth story.
- CI proven via the clean-container equivalent; hosted-run verification pending a remote.

## Interview notes — 5 likely questions

1. **Why correlation IDs + metrics instead of distributed tracing (OTel/Jaeger)?**
   A trace backend is one more stateful system to operate and defend. At this scale, one
   traceId grepped across JSON logs answers "where did this submission spend time", and
   histograms answer latency questions fleet-wide. The hard part — propagating context across
   the async RabbitMQ hop — is implemented either way (payload field → MDC restore in every
   consumer); OTel's API can be layered on that plumbing later without redesign. Trade-off
   accepted: no flame-graph view of cross-service spans.
2. **How does a traceId survive the queue hop, and why does each consumer restore MDC?**
   HTTP threads carry MDC, but a consumer thread is a different thread processing a message
   produced by a different service — thread-local context does not travel. The producer stamps
   the traceId into the message; each of the 4 consumers puts it into MDC before handling and
   clears it after, so every log line on the async path carries the same id. Miss one consumer
   and the trail dies exactly at the async boundary — the gate greps all hops to prove it.
3. **Why publish a percentile histogram instead of just client-side p95?**
   Client-side percentiles (`publishPercentiles`) are computed per instance and cannot be
   averaged across instances — the p95 of two workers' p95s is not the fleet p95. Histogram
   buckets are additive: Prometheus sums buckets across workers and `histogram_quantile`
   computes a true fleet-wide quantile. Cost: more series (one per bucket) and quantile error
   bounded by bucket width. With horizontally scaled workers this is the only correct option.
4. **How do 429s get into gateway metrics when the rate limiter short-circuits the chain?**
   The metrics GlobalFilter runs early (order −300) and wraps `chain.filter(...)` with
   `doFinally`. When the rate limiter rejects, it sets 429 and completes the chain without
   proxying — the wrapper's `doFinally` still fires, reads the final response status, and
   records the sample. Rejected traffic is often the most important traffic to see; a filter
   that only times proxied requests would make floods invisible exactly when they happen.
5. **Tell me about a bug your own observability caught.**
   Two good ones. (a) The judge p95 panel was empty — not a PromQL mistake: the worker was
   missing from the scrape list, so its Timer never left the process. Empty panels are a
   signal, not a cosmetic issue. (b) The gate's "no sandbox containers left" check failed
   after a TLE: Docker's kill is async, and force-remove immediately after it fails with
   "did not receive an exit event"; single-attempt cleanup leaked the container and volume.
   Fix waits for the exit event and retries removal — a leak that would have accumulated one
   container + volume per timed-out submission in production.
