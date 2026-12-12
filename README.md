# Online Judge

A production-style, microservice-based online judge (Codeforces/LeetCode-like) built as a
backend portfolio project. The story this repo tells: **async job orchestration and
untrusted-code execution** — transactional outbox → RabbitMQ priority queue → horizontally
scaled, sandboxed judge workers → verdict pipeline → live SSE push → Redis-backed leaderboard.

**Stack:** Java 17 · Spring Boot 3 · Maven multi-module · PostgreSQL (database-per-service) ·
Redis · RabbitMQ · MinIO · Docker sandboxing · Spring Cloud Gateway · SSE (no WebSockets) ·
Flyway · Testcontainers · Prometheus/Grafana · k6.

## Status

**All 10 phases complete (2026-12-11).** Phase 9: k6 sustained-rate ramp found the real
breakpoint — ~1.4 verdicts/s per worker, queue backup from ~1.5 submits/s (peak 876 at
9.4 offered/s), probe p95 51.2 s under backlog; horizontal scale-out gave **1.7× throughput**
(median e2e 3.08 → 1.02 s); **all 2,564 load submissions verified AC in Postgres**. SSE ramp
held **1,200 concurrent gateway connections** with 0 errors, 0.8–1.9 s live delivery, and zero
emitter leaks. Cold start measured: 3.4 s first run vs 1.2 s steady. The load test caught a real
observability bug — static DNS scrape targets counted only 1 of N scaled worker replicas —
fixed with Docker service discovery (Phase 8 gate re-run 36/36). 122/122 tests, gates
22+25+32+32+52+37+36+36, CI proven via clean-container equivalent. Single shared host —
these are its ceilings, not production numbers; write-up has the honest caveats.
See [docs/phase9-notes.md](docs/phase9-notes.md) · [docs/resume-summary.md](docs/resume-summary.md) · [docs/walkthrough.md](docs/walkthrough.md) · [docs/phase8-notes.md](docs/phase8-notes.md) · [docs/phase7-notes.md](docs/phase7-notes.md) · [docs/phase6-notes.md](docs/phase6-notes.md) · [docs/phase5-notes.md](docs/phase5-notes.md) ·
[docs/phase4-notes.md](docs/phase4-notes.md) · [docs/phase3-notes.md](docs/phase3-notes.md) ·
[docs/phase2-notes.md](docs/phase2-notes.md) · [docs/phase1-notes.md](docs/phase1-notes.md).

| phase | scope | status |
|---|---|---|
| 0 | architecture, contracts, ADRs | approved |
| 1 | common + user-service + auth-service | complete (17 tests, gate 22/22) |
| 2 | problem-service + test-set storage | complete (27 tests, gate 25/25) |
| 3 | submission-service + RabbitMQ + outbox | complete (42 tests, gate 32/32) |
| 4 | judge-worker + sandbox | complete (64 tests, gate 32/32) |
| 5 | contest-service + leaderboard-service | complete (86 tests, gate 52/52) |
| 6 | notification-service + SSE infrastructure | complete (99 tests, gate 37/37) |
| 7 | gateway, rate limiting, resilience, caching | complete (117 tests, gate 36/36) |
| 8 | observability, CI/CD | complete (122 tests, gate 36/36, CI-equivalent green) |
| 9 | load testing, tuning, final docs | complete (breakpoint + 1.7× scale-out + 1200 SSE, all measured) |

## Frontend

A complete dependency-free multi-page UI (vanilla JS, no build step). Source lives in
`api-gateway/src/main/resources/static/`; the `frontend` nginx container serves it at
`http://localhost/` and reverse-proxies `/api/` to the gateway (which also still serves the
same files at `:8080` for dev): home, problems browse with difficulty/tag filters and
pagination, problem page with editor + live verdict timeline, submission history + detail,
contests with live standings grid (per-problem cells, freeze badge, end-of-contest handling),
notifications inbox (mark-read, live prepend, cursor resume), profile (rename, email verify,
password reset via the dev-token endpoint), auth pages, and an ADMIN console (problem
create/edit, test-set zip upload + versions, contest create). Shared `core.js` handles rotated
refresh tokens (single-flight), FormData uploads, and SSE over fetch with header-based
Last-Event-ID resume — single-use stream tokens make EventSource's auto-reconnect unusable.
The original single-page demo lives on at `/demo.html`.

The nginx proxy is SSE-safe (`proxy_buffering off`, 3600s read timeout — the 15s heartbeats
keep streams alive). One deliberate trade-off: the gateway keys anonymous rate limits on the
TCP peer address and ignores `X-Forwarded-For` (client-spoofable), so logged-out traffic behind
nginx shares one 10 req/s bucket; authenticated traffic is per-user and unaffected. A production
deployment would resolve client IPs from a trusted proxy instead.

```bash
cd docker && docker compose up -d     # wait for 8/8 health
bash scripts/demo-setup.sh            # admin + 4 problems + running & frozen contests
# open http://localhost/ (nginx frontend) — register, join a contest, submit, watch it live
```

Headless QA (system Chrome + out-of-tree puppeteer-core):
`npm i --prefix /tmp/demo-qa puppeteer-core` then
`NODE_PATH=/tmp/demo-qa/node_modules node scripts/qa-full-ui.js` — **70 checks** (auth lifecycle
incl. refresh rotation + family revocation, filters, verdicts AC/WA/CE, contest grid/freeze/bye,
inbox resume, admin writes, XSS-inert rendering, clean console); and
`... node scripts/qa-demo-ui.js` — 13-check demo regression.
Set `UI_BASE=http://localhost` to run either suite against the nginx container instead of the gateway.
Screenshots: [home](docs/ui-home.png) · [problem](docs/ui-problem.png) ·
[contest](docs/ui-contest.png) · [inbox](docs/ui-notifications.png) · [demo](docs/demo-ui.png).

## Architecture

Full proposal: [docs/architecture.md](docs/architecture.md) — component + sequence diagrams
(paste-ready Mermaid), data model per service, REST/SSE contracts, message schemas, sandbox
threat model, repo layout, phase exit gates.

Decisions and trade-offs: [docs/adr.md](docs/adr.md).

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

## Deliberate simplifications (vs Codeforces-scale)

Approved cuts — see ADR-12…16: no tracing backend (correlation-ID logs + metrics), Compose
instead of K8s/KEDA (scaling design documented + local scale-out demo), dev-mode email
transport, no custom checkers, no warm container pool. Each is documented with the trade-off
it accepts. Contest priority uses one RabbitMQ priority queue (ADR-05, approved deviation).
