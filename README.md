# Online Judge

[![CI](https://github.com/A-K-2006/oj/actions/workflows/ci.yml/badge.svg)](https://github.com/A-K-2006/oj/actions/workflows/ci.yml)

A distributed online judge. Users submit C++17, Java 17 or Python 3 code; it is compiled and run against hidden test cases inside locked-down Docker containers, and the verdict is pushed back to the browser live. Contests have ICPC-style scoring and a live leaderboard.

This is a personal backend project. I built it to learn three things properly: reliable asynchronous job processing, running untrusted code safely, and operating a multi-service system (metrics, load testing, failure handling). It runs locally with Docker Compose. **It is not deployed anywhere**, and the [limitations](#limitations) section says what is missing.

| | |
|---|---|
| Stack | Java 17, Spring Boot 3.3, Spring Cloud Gateway, PostgreSQL 16, Redis 7, RabbitMQ 3.13, MinIO, Flyway, Resilience4j |
| Sandbox | Docker (one hardened container per run, driven through docker-java) |
| Observability | Micrometer, Prometheus, Grafana, JSON logs with a trace ID |
| Testing | JUnit 5, Mockito, Testcontainers, k6 |
| Size | 9 services plus a shared library, about 9,000 lines of Java and 130+ tests |

<p>
  <img src="docs/ui-problem.png" alt="Problem page with editor and live verdict timeline" width="49%">
  <img src="docs/ui-contest.png" alt="Contest page with live standings" width="49%">
</p>

## What it does

- Register, log in, browse problems (filters, tags, pagination), write code in the browser and submit.
- Each submission is judged in the background. The page shows `PENDING → RUNNING → verdict` live, without polling.
- Verdicts: `AC`, `WA`, `TLE`, `MLE`, `RE`, `CE`, `PE` (output flood), plus `SYSTEM_ERROR` and `REJECTED` for infrastructure problems.
- Contests: registration, a submission window, ICPC scoring (solves, then penalty, with 20 minutes per wrong attempt), a live standings table, and a freeze period at the end.
- Per-user notification inbox with live updates.
- Admin console: create and edit problems, upload versioned test sets (a zip of `.in`/`.out` files), create contests.

The frontend is plain HTML and JavaScript with no build step. It is there to exercise the backend, not to be a polished product UI.

## Architecture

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
        SB["sandbox containers<br/>no network · read-only root<br/>pids/mem/cpu caps"]
    end

    subgraph Infra["Infrastructure"]
        PG[("PostgreSQL<br/>database per service")]
        RD[("Redis<br/>rate limit · ZSET standings<br/>pub/sub fan-out · stream tokens")]
        MQ[["RabbitMQ<br/>execution (priority) · results<br/>notifications · DLQs"]]
        MO[("MinIO<br/>versioned test sets")]
    end

    Client -->|HTTP| GW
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

The path of one submission:

1. The gateway validates the JWT and applies a per-user or per-IP rate limit, then routes to **submission-service**.
2. Submission-service checks the `Idempotency-Key`, looks up the problem (and, for contests, checks the contest window), and writes the submission row and an **outbox** row in a single database transaction. It returns `202`.
3. A poller reads unpublished outbox rows (`FOR UPDATE SKIP LOCKED`) and publishes them to RabbitMQ with publisher confirms. Contest submissions get priority 10, practice submissions 0.
4. A **judge-worker** takes the job (prefetch 1, manual ack), downloads the test set from MinIO and verifies its checksums. It compiles once, then runs each test in a fresh sandbox container, stopping at the first failure.
5. The worker publishes the verdict. Submission-service applies it through a status state machine, so duplicates and out-of-order messages are ignored, and writes the follow-up events (notification, leaderboard update) through the same outbox.
6. **notification-service** pushes the verdict to the browser over SSE. **leaderboard-service** updates the contest standings.

## Design decisions worth reading

Each of these has a longer write-up with alternatives and trade-offs in [`docs/adr.md`](docs/adr.md).

**No lost jobs between the database and the queue.** Writing to the database and then publishing to RabbitMQ can lose a job if the process dies in between. The outbox pattern removes that gap. The cost is that delivery is *at-least-once*, not exactly-once: a crash after the broker confirms but before the row is marked published causes a re-publish. Every consumer is idempotent (workers skip finished submissions, the verdict state machine only moves forward, the leaderboard and notifications keep a processed-events ledger). There is an integration test that leaves an unpublished outbox row behind, as a crashed process would, and checks that it still gets queued.

**Sandboxing untrusted code.** Every compile and every test run is a separate sibling container, started through the Docker API, with: no network, read-only root filesystem, memory limit with swap disabled, CPU quota, 64-process limit, all Linux capabilities dropped, `no-new-privileges`, a non-root user, and a seccomp profile (Docker's default profile plus extra denies for things like `ptrace`, `bpf`, `unshare` and the new mount API). Output is capped, and a wall-clock watchdog kills runaway programs. The integration tests run real hostile programs: an infinite loop, a memory hog, a fork bomb, a network call, an output flood, and a check that the host Docker socket is not reachable from inside the sandbox. This is defence in depth, not a proof of isolation. See [limitations](#limitations).

**Infrastructure failures never become wrong answers.** If the worker cannot reach storage, Docker, or another service, the job is retried (up to 3 attempts), then published as `SYSTEM_ERROR` and parked in a dead-letter queue. A checksum mismatch on test data goes down the same path.

**Live updates over SSE, not WebSockets.** Updates only flow server to client, and SSE works through the gateway with plain HTTP semantics. Browsers cannot send headers from `EventSource`, so a client first obtains a 30-second, single-use stream token (Redis `GETDEL`). Missed events are replayed from the database using `Last-Event-ID`. Redis pub/sub fans events out across notification-service instances. Pub/sub can drop messages, so the database is the source of truth and the replay closes any gap. The server sends heartbeats every 15 s and allows 5 concurrent streams per user.

**Leaderboard.** Standings live in a Redis sorted set for fast reads and are mirrored in PostgreSQL so they can be rebuilt after a Redis loss. During the freeze, writes to the sorted set are paused while the mirror keeps updating.

**Gateway.** It validates JWTs, strips any client-supplied identity headers, blocks `/internal/**`, applies two rate-limit tiers (about 20 req/s per authenticated user, 10 req/s per anonymous IP, in Redis), and puts a circuit breaker with a fallback in front of each service.

**Auth.** Passwords use BCrypt (cost 12). Access tokens are 15-minute HS256 JWTs. Refresh tokens are rotated on every use, and presenting an already-used one revokes the whole token family.

**Observability.** Logs are JSON, with one trace ID carried across HTTP and every RabbitMQ hop. Prometheus scrapes all services and RabbitMQ, and a provisioned Grafana dashboard shows submissions per second, queue depth, judge latency, verdict mix, active SSE connections and 429s.

## Measured results

I load-tested on my own development machine: 8 cores and 6.7 GB RAM, with the desktop, all containers and the load generator on the same host. The test submission was a trivial one-test Python program that is accepted. So this measures **orchestration** (outbox, queue, container lifecycle, verdict, push), not compile-heavy or multi-test workloads, and the numbers are this machine's limits, not production figures. Details and raw numbers are in [`docs/phase9-notes.md`](docs/phase9-notes.md).

| What | Result |
|---|---|
| Throughput of one worker | about 1.4 verdicts/s |
| Where one worker falls behind | the queue grows steadily above about 1.5 submissions/s; it peaked at 876 jobs at 9.4 submissions/s offered |
| Latency under that backlog | median 3.1 s, p95 51 s (submit to verdict) |
| Latency with no backlog | about 1.2 s; the first submission after a worker boots takes about 3.4 s |
| Two workers | about 1.7× throughput (not 2×, because the test machine was CPU-bound); p95 fell to 24 s |
| Correctness under load | all 2,564 load-test submissions reached the expected verdict (`AC`), checked in PostgreSQL after the run, not only through HTTP status codes |
| SSE | 1,200 concurrent streams through the gateway, 0 connection errors, 0.8 to 1.9 s from verdict to browser, connection count back to 0 within 32 s of disconnect. 1,200 was the highest level I tried, not a measured limit. |

The load test also found a real monitoring bug. Prometheus reached the workers through one DNS name, which resolves to a single replica, so with two workers the dashboard showed half the real throughput. Worker logs showed about 2.4 verdicts/s against about 1.2 on the dashboard. I switched the scrape config to Docker service discovery and re-ran the checks.

To reproduce: `loadtest/submit-rate.js` (k6), `loadtest/sse-ramp.js` (Node), and `loadtest/watch-queue.sh`. The commands are in the phase 9 notes.

## Running it

You need Docker with Compose v2. Running the tests also needs JDK 17 and Maven. The full stack is about 16 containers; allow several GB of free RAM.

```bash
git clone https://github.com/A-K-2006/oj.git && cd oj

# one time: build the sandbox images (C++, Java, Python). The worker refuses to start without them.
bash scripts/build-judge-images.sh

# start everything (the first build downloads dependencies and takes a while)
docker compose up -d --build

# optional demo data: an admin user, 4 problems with test sets, 2 contests (needs curl and python3)
bash scripts/demo-setup.sh
```

Then open <http://localhost/> (nginx frontend; the gateway also serves the same files on <http://localhost:8080/>). The demo script creates an admin account, `demo-admin@judge.local` with password `password123`, for local use only.

| URL | What |
|---|---|
| <http://localhost:3000> | Grafana, dashboard "Judge Overview" (anonymous admin, local only) |
| <http://localhost:9090> | Prometheus |
| <http://localhost:15672> | RabbitMQ management (`judge` / `judge`) |
| <http://localhost:9001> | MinIO console (`judgeadmin` / `judgeadmin`) |

Scale the judge tier:

```bash
docker compose up -d --scale judge-worker=2 judge-worker
```

Run the tests (needs Docker, because they use Testcontainers and start real sandbox containers):

```bash
bash scripts/build-judge-images.sh
mvn verify
```

`scripts/verify-phase*.sh` are end-to-end checks that run against a live stack, and `scripts/qa-full-ui.js` drives the UI in headless Chrome (`puppeteer-core`).

## Limitations

- **Local only.** There is no cloud deployment, no Kubernetes, and no autoscaler. Scaling is shown with `--scale judge-worker=N` and described in the docs, not deployed.
- **Sandbox trust model.** The worker mounts the Docker socket, which is root-equivalent on the host. That is acceptable on a dev machine. A real deployment would need dedicated judge hosts or a stronger runtime such as rootless Docker or gVisor. The container flags reduce risk but do not guarantee safety against kernel-level escapes.
- **Latency.** Each test starts a fresh container, with no warm pool. This keeps runs isolated from each other and costs a fixed latency per test.
- **Judging features.** Three languages. Output comparison is exact (ignoring trailing whitespace) or token-based. No custom checkers, no interactive problems, no partial scoring. Time limits are enforced by a wall-clock watchdog; the reported time is CPU time.
- **Secrets and defaults.** Compose and `application.yml` contain development secrets (JWT secret, internal secret, database and MinIO passwords) and a dev profile that exposes email and password-reset tokens through an endpoint, because there is no real email delivery. Override all of it before exposing this anywhere. JWTs use one shared HS256 secret across services.
- **Rate limiting behind the nginx container.** Anonymous limits use the TCP peer address and deliberately ignore `X-Forwarded-For` (clients can fake it), so all anonymous traffic behind nginx shares one bucket. Authenticated traffic is per user.
- **Operations gaps.** Dead-letter queues have no replay tool. Observability is logs plus metrics, with no distributed-tracing backend. The leaderboard rebuild reads from the PostgreSQL mirror only, so it does not cover losing that database.
- **Not implemented.** Real email, contest-start notifications, custom checkers, and equal-score tie-breaking by last solve time (ties are broken by user ID).
- **Load-test scope.** One machine, one trivial workload (see above).

## Repository layout

```
common/                shared library: API envelope, exceptions, JWT utils, message types, enums
api-gateway/           routing, JWT validation, rate limiting, circuit breakers; also serves the static UI
user-service/          registration, profile, email-verify and password-reset token flow
auth-service/          login, refresh-token rotation, stream tokens
problem-service/       problems, tags, versioned test sets (metadata in PostgreSQL, files in MinIO)
submission-service/    submit API, idempotency, outbox poller, verdict state machine, event log
judge-worker/          RabbitMQ consumer, sandbox runner (docker-java), verdict mapping
contest-service/       contests, registration, submission windows
leaderboard-service/   ICPC scoring, Redis sorted-set standings, PostgreSQL mirror, rebuild
notification-service/  notifications and all SSE endpoints (submission, user, standings)
docker/                Compose file, language images, seccomp profile, Prometheus and Grafana config
frontend/              nginx image that serves the UI and proxies /api to the gateway
loadtest/              k6 and Node load scripts
scripts/               image build, demo data, end-to-end checks, UI QA
docs/                  architecture, decision records, per-phase development notes
```

## Documentation

- [`docs/architecture.md`](docs/architecture.md): diagrams, data model per service, REST and SSE contracts, message schemas, sandbox threat model.
- [`docs/adr.md`](docs/adr.md): the design decisions, with the alternatives considered and the cost accepted.
- [`docs/phase9-notes.md`](docs/phase9-notes.md): the load-test write-up.
- `docs/phase1-notes.md` to `phase8-notes.md`: development notes for each build phase, including bugs found along the way.
