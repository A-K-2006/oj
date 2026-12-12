# Resume summary — Online Judge (1 page)

**Online Judge — distributed code-execution platform** · Java 17, Spring Boot 3, PostgreSQL,
RabbitMQ, Redis, MinIO, Docker, Spring Cloud Gateway, SSE, Prometheus/Grafana, k6, GitHub Actions
· 9 microservices, Maven multi-module, Flyway, Testcontainers · repo: `judge-parent`

## Bullets (every number measured — provenance below)

- Built a 9-service online judge with reliable async orchestration: idempotent submits +
  transactional outbox (SKIP LOCKED poller, publisher confirms) feeding a priority RabbitMQ
  queue — crash-between-write-and-publish proven safe by a kill-point integration gate.
- Sandboxed untrusted code in per-run hardened Docker containers (no network, read-only rootfs,
  pids/mem/CPU caps, cap-drop, seccomp, non-root); abuse suite (fork bomb, memory hog, network
  call, socket read, output flood) contained with correct verdicts; SYSTEM_ERROR retry→DLQ so
  infra failures never surface as wrong answers.
- Load-tested with k6 and found the real breakpoint: ~1.4 verdicts/s per worker, queue backup
  from ~1.5 submits/s; demonstrated 1.7× throughput via horizontal scale-out; **all 2,564
  load-test submissions reached the correct verdict** (verified in Postgres, not just green
  thresholds).
- Caught and fixed an observability correctness bug under scale: static DNS scrape targets
  counted only 1 of N worker replicas (Prometheus reported half the true throughput); replaced
  with Docker service discovery and re-verified the 36-check observability gate.
- Pushed verdicts live over SSE through the gateway: single-use stream tokens, Last-Event-ID
  resume, Redis pub/sub cross-instance fan-out, heartbeats + emitter caps; verified **1,200 concurrent SSE connections** through the gateway with zero connection
  errors, 0.8–1.9 s live verdict delivery, and zero emitter leaks (gauge back to 0 ≤32 s after
  disconnect).
- 122 unit/Testcontainers tests + 8 measured live exit gates (272 checks total) + CI workflow
  proven in a clean-container equivalent; one traceId in JSON logs across HTTP and all 4 queue
  hops; Grafana dashboard with fleet-aggregatable latency histograms.

## Number provenance (defend any claim)

| claim | source |
|---|---|
| 1.4 verdicts/s/worker; breakpoint ~1.5/s; queue peak 876 | k6 ×1 run 2026-12-11, 30 s Prometheus windows (`/tmp/lt-watch-x1.csv`), phase9-notes |
| 1.7× at ×2 (~2.4/s aggregate) | per-worker log counts 70–74/min each during sustained ×2 load; probe p95 51.2→23.9 s |
| 2,564 submissions all AC | Postgres `submissions` counts by idempotency-key cohort after drain (1275 + 1289) |
| Prometheus replica undercount | logs 2.4/s vs metrics 1.2/s during ×2; docker_sd fix; gate 8 re-run 36/36 |
| cold start 3.4 s vs 1.2 s steady | 4 timed submissions after worker boot (phase9-notes) |
| 122 tests / gates 22+25+32+32+52+37+36+36 | mvn verify (host + clean-container CI), scripts/verify-phase*.sh RESULT lines |
| 1,200 SSE conns, 0 errors, 0.8–1.9 s delivery, cleanup ≤32 s | `loadtest/sse-ramp.js` staged run 2026-12-11, per-stage JSON (`/tmp/sse-ramp-summary.json`), phase9-notes |

## Links

- Architecture + ADRs: `docs/architecture.md`, `docs/adr.md`
- Load-test write-up: `docs/phase9-notes.md` · 2-min walkthrough: `docs/walkthrough.md`
- Per-phase notes with interview Q&As: `docs/phase1-notes.md` … `docs/phase9-notes.md`
