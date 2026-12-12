# Phase 9 — load testing, tuning, final docs

## What was built

- `scripts/loadtest-setup.sh` — fixture: admin + published problem + 1-test AC set, env in
  `/tmp/lt-env.sh`.
- `loadtest/submit-rate.js` (k6) — open-loop offer via ramping VUs (**one registered user per
  VU**, paced 5.5 s to stay under the 5 s per-user cooldown; registration/login direct to
  services so the gateway budget goes to submissions), plus a 2-VU closed-loop probe measuring
  submit→final-verdict e2e. Business-outcome counters (`lt_accepted`, `lt_cooldown_429`,
  `lt_gateway_429`, `lt_errors`, `lt_probe_ac/other`) — green HTTP thresholds alone are not proof.
- `loadtest/sse-ramp.js` — zero-dependency Node (k6 has no streaming SSE client): staged
  concurrent gateway SSE connections, heartbeat counts, live verdict-delivery probes, emitter
  cleanup timing via Prometheus, **memory guard aborts below 300 MiB available**.
- `loadtest/watch-queue.sh` — 5 s Prometheus samples (queue depth, verdict count, accepted,
  emitters) to CSV during runs.
- **Tuning applied:** Prometheus Docker service discovery for judge-workers (see below).
- Final README, `docs/resume-summary.md` (1 page, measured bullets + provenance),
  `docs/walkthrough.md` (2-minute system design script).

## How to run

```bash
cd docker && docker compose up -d          # full stack incl. Prometheus/Grafana
bash scripts/loadtest-setup.sh && source /tmp/lt-env.sh
bash loadtest/watch-queue.sh /tmp/lt-watch.csv &
k6 run -e PROBLEM_ID -e STAMP loadtest/submit-rate.js
# scale-out comparison:
docker compose up -d --scale judge-worker=2 judge-worker   # then re-run k6 with a fresh STAMP
# SSE ramp (guarded):
PROBLEM_ID=$PROBLEM_ID STAMP=sse$(date +%s) node loadtest/sse-ramp.js 100,300,600,900,1200
```

## Results (measured 2026-12-11, single shared host — NOT production ceilings)

Host: 8 cores, 6.7 GB RAM, desktop + full 15-container stack + load generator co-located.
Load average ~6/8 during the ×2 run. Every number below is from an executed run; ground truth
for verdicts is the submissions DB and worker logs, not just metrics.

### Sustained-rate ramp, worker ×1 (320 s, 5→60 VUs, offered ≈0.5→9.4 submits/s)

- 1271 accepted (+4 cold-start probes = 1275), **0 HTTP failures, 0 cooldown/gateway 429s** —
  per-VU pacing kept the offer real instead of load-testing the rate limiter.
- **Drain ceiling ≈1.4–1.5 verdicts/s** (30 s windows: 1.15–1.8). Queue backs up from
  ~1.6 offered/s, grows monotonically past ~2/s → **breakpoint ≈1.5 submits/s**.
- Queue peaked **876**; probe e2e submit→verdict: min 1.04 s, med 3.08 s, p90 24.1 s,
  **p95 51.2 s**, max 120 s (one probe exceeded its 120 s poll window at peak backlog; its
  verdict arrived later).
- **Business outcome: all 1275 load submissions AC in the DB** after drain.

### Scale-out comparison, worker ×2 (same ramp, fresh user cohort)

- 1289 accepted, 0 failures, **46/46 probes AC within the poll window** (vs 30/31 at ×1).
- **True aggregate drain ≈2.4 verdicts/s** — per-worker log counts 70–74/min each during
  sustained load = **1.7× the ×1 ceiling** (per-worker rate dips from ~1.4 to ~1.2/s: CPU
  contention on the shared host, load ~6/8).
- Probe e2e: med **1.02 s** (vs 3.08), p90 12.1 s (vs 24.1), **p95 23.9 s** (vs 51.2),
  max 62 s (vs 120 s timeout). Queue peak **705** (vs 876).
- **All 1289 AC in the DB.** The ×1 backlog (818) drained in 342 s once scaled to ×2.

### The bug the load test caught: Prometheus undercounted scaled workers

During ×2, Prometheus reported ~1.2 verdicts/s while worker logs proved ~2.4/s. Cause: a
**static DNS scrape target (`judge-worker:8090`) resolves to ONE replica IP** — half the fleet
was invisible, and the Grafana verdict/latency panels would lie under scale-out. Fix:
`docker_sd_configs` (name filter `judge-worker`, 5 s refresh) + relabel instance/address, docker
socket mounted read-only into Prometheus, container run as root (the image's default `nobody`
gets permission denied on the root:docker 0660 socket — socket access is root-equivalent anyway,
same trust decision as the worker's socket mount). Verified: **11/11 targets at ×2 with both
replicas scraped per-instance, 10/10 at ×1, Phase 8 gate re-run 36/36.**

### Cold start (ADR-16, measured)

First submission after worker boot: **3.42 s** e2e; next three: 1.20 / 1.25 / 1.22 s →
**~2.2 s one-time overhead** (first container create, image layers, JIT, pools). Every run still
gets a fresh container (no warm pool — the approved isolation-over-latency trade).

### SSE progressive ramp (guarded)

Stages 100 → 300 → 600 → 900 → **1200 concurrent gateway SSE connections** (1 per registered
user; per-user cap is 5), 45 s hold each plus live verdict-delivery probes:

- **0 connection errors at every stage**; heartbeats observed on every connection (min 4/conn).
- Live submit→SSE-event delivery on sampled connections: **0.78–1.92 s** across all stages.
- After closing all connections, the emitter gauge returned to 0 in **18–32 s** per stage —
  consistent with the known dead-client detection lag (≤2×15 s heartbeat cycles). **No emitter
  leaks at any stage**, including 1200.
- Memory guard never fired; lowest available RAM was **945 MiB at 1200 connections**.
- 1,200 is this ramp's measured top stage, **not a proven host ceiling** — higher counts untested.
- First run aborted at stage 300 on a **script bug** (per-stage user-tag counter reset →
  duplicate registration 409); fixed with a global counter and re-run clean. Test-harness bug,
  not product.

### Tuning decisions (only what the numbers justified)

- **Applied:** Prometheus Docker SD — a correctness fix proven by the log-vs-metric discrepancy.
- **Not applied:** worker listener concurrency >1 — host already at load ~6/8 during ×2;
  horizontal scale-out is the defensible path (ADR-13) and vertical concurrency is a documented
  tunable, not a free win on a shared box.
- **Not applied:** outbox poll interval (250 ms) — it moves the ~1 s latency floor by ≤200 ms
  but does not move the breakpoint; extra DB load unjustified at this scale.

## Honest caveats

- Single shared host: load generator, desktop, and all 15 containers compete for CPU/RAM.
  These are **this host's** ceilings, not production numbers; the ×2 result (1.7×, not 2×)
  shows the contention honestly.
- The fixture is a 1-test AC python submission — it isolates **orchestration** throughput
  (outbox → queue → sandbox lifecycle → verdict → status), not compile-heavy or multi-test
  workloads (Java ×3 time multiplier would lower the ceiling further).
- k6 thresholds were green AND business outcomes were verified in the DB (all 2564 load
  submissions AC) — the ticketBooking lesson: green thresholds with 0 successful bookings
  is a failed test.

## Interview notes — 5 likely questions

1. **Where does the system break first, and how do you know?**
   The worker drain ceiling: ~1.4 verdicts/s per worker (sequential, prefetch 1, ~1.2 s per
   sandboxed run). Offer past ~1.5/s and the execution queue grows monotonically — 876 deep at
   9.4 offered/s — and e2e latency becomes queue wait (p95 51 s). I attribute it with
   server-side metrics (queue depth, verdict counter rate) cross-checked against worker logs
   and the DB, not by guessing from client errors: HTTP stayed 0% failed throughout.
2. **Why didn't doubling workers double throughput?**
   Two reasons, both measured. (a) Shared-host CPU contention: per-worker rate dipped 1.4→1.2/s
   at load ~6/8, so aggregate was 1.7×. (b) The metrics themselves lied: a static DNS scrape
   target resolves to one replica IP, so Prometheus saw half the fleet. Logs proved 2.4/s;
   I replaced the static target with Docker service discovery and re-verified the whole
   observability gate. Lesson: under scale-out, validate that your monitoring scales too.
3. **Why one registered user per VU with pacing?**
   The product has a 5 s per-user submit cooldown and tiered gateway token buckets. A single
   user flooding would measure the rate limiter, not the judge — and every request would 429
   while thresholds stayed green. Register-once-per-VU + 5.5 s pacing keeps offers legitimate;
   0 cooldown/gateway 429s in both runs proves the load reached the pipeline.
4. **Cold start vs warm pool — what did you measure?**
   First submission after worker boot: 3.4 s vs 1.2 s steady (~2.2 s one-time). Every run still
   creates a fresh container: the warm pool would cut latency but shares container state
   between runs and adds lifecycle/leak complexity — weaker isolation story. ADR-16 accepts
   the latency; the number is now measured, not hand-waved.
5. **How do you know the load test actually tested anything?**
   Business outcomes, not thresholds: every accepted submission must reach a verdict, and for
   this fixture every verdict must be AC. I verified all 2564 load submissions AC in Postgres
   after drain, probe latencies match queue-depth math, and the one probe that exceeded its
   poll window at peak backlog was accounted for (verdict arrived later), not dropped.
