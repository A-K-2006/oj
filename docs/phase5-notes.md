# Phase 5 — contest-service + leaderboard-service

## What was built

Two new modules, same conventions as Phases 1–4 (common module scanned, Flyway, JPA validate,
Testcontainers, internal-secret Feign):

**contest-service (:8085, `contests_db`)**
- `contests` / `contest_registrations` / `contest_problems` (composite PKs, auto labels A…Z).
- Status is **derived from the clock on read** (SCHEDULED/RUNNING/FINISHED); the stored column is
  lazily synced. No scheduler, no drift.
- Public: list, details (problem ids hidden before start for non-registrants; labels always
  visible), idempotent register (409 after finish), standings proxy → leaderboard via Feign.
- ADMIN create validates every problem through problem-service's internal API (exists +
  published); problem-service down → 503, fail-closed.
- Internal: `GET /internal/contests/{id}/window?userId` → `{allowed}` = **RUNNING ∧ registered** —
  the exact contract submission-service's `ContestClient` has been fail-closing against since
  Phase 3. `GET /internal/contests/{id}` → timing (start/end/freeze/status) for leaderboard.

**leaderboard-service (:8086, `leaderboard_db`)**
- Consumes `leaderboard-queue` (`leaderboard.update` on `results-exchange`, emitted by
  submission-service's outbox on final contest verdicts). Manual acks, DLQ on failure.
- **Exactly-once**: `processed_events` PK ledger (`INSERT … ON CONFLICT DO NOTHING` returns 0 →
  skip) inside the same tx as the standings upsert (`insertStub` + `SELECT … FOR UPDATE`).
- **ICPC scoring** in a pure static `ScoringEngine`: penalty = Σ solve-minute-from-start +
  20 × wrong attempts before first AC; post-AC events ignored; wrong = WA/TLE/MLE/RE/PE (and
  null status); **CE and SYSTEM_ERROR excluded** (additive `status` field on `LeaderboardUpdate`).
- **Serving**: Postgres `standings` mirror is authoritative; Redis ZSET `lb:{contestId}` with
  score `solved·10⁹ − penalty` (53-bit mantissa safe). DB commits first, Redis second; a Redis
  failure after commit is logged and repaired by rebuild — never a nack (mirror already has it).
- **Freeze**: during the last `freeze_minutes`, mirror keeps updating, ZSET writes are skipped
  (the ZSET *is* the frozen snapshot), `lb:dirty:{id}` marks pending updates. First live read
  after contest end replays the mirror, clears the flag, bumps the version.
- **Rebuild**: `POST /internal/leaderboard/{id}/rebuild` (secret + ADMIN) wipes the ZSET and
  replays the mirror. Gate-proven byte-identical snapshot after `DEL`.
- **Live**: `GET /api/contests/{id}/standings/live` → `{contestId, version, frozen, rows}`;
  rank = score desc, **userId asc tiebreak**; `perProblem` detail merged from the mirror.
- **Publish**: 1s-coalesced dirty-flag flush → `PUBLISH sse:contest:{id}` with
  `{contestId, version, frozen}` — the feed Phase 6's notification-service will subscribe to.
- Contest timing fetched per-event via Feign, cached unboundedly in-memory (timing is immutable:
  no contest-update endpoint exists).

**Touched existing code**: `LeaderboardUpdate` + `status` (additive, Jackson tolerates absence),
`VerdictService` passes the status name, compose + postgres-init add the two services/DBs.

## How to run

```bash
docker compose -f docker/docker-compose.yml up --build -d
# stale pgdata volume? init scripts don't rerun — create the new DBs once:
docker exec docker-postgres-1 psql -U judge -c "CREATE DATABASE contests_db"
docker exec docker-postgres-1 psql -U judge -c "CREATE DATABASE leaderboard_db"
```

## How to verify

```bash
mvn verify                      # 86 tests, Testcontainers + real Docker sandbox
bash scripts/verify-phase5.sh   # live gate against the running stack (needs judge images)
```

The gate seeds two problems and a running contest, registers two users, pushes **real
submissions through the worker** (WA-then-AC + a second AC for A, AC for B), and compares the
live standings against a fixture hand-computed from the submissions' recorded `created_at`
timestamps (`minute = floor((createdAt − start)/60)`, penalty = Σ minutes + 20 × wrong). It then
probes: coalesced Redis publish (live `SUBSCRIBE`), ZSET wipe → rebuild → identical snapshot,
freeze (mirror updates / ZSET static / dirty flag), fail-closed 503 with contest-service stopped,
and the RBAC/secret negatives.

## Measured results (2026-12-01)

- `mvn verify`: **86 tests, 0 failures** (4:01) — common 9, user 5, auth 7, problem 10,
  submission 11, worker 22, **contest 8, leaderboard 14** (8 flow + 6 scoring).
- Live Phase 5 gate: **52/52** — fixture A solved 2 penalty 10+20+10=40, B solved 1 penalty 10;
  mirror `2:40`, ZSET score `1999999960`, ledger exactly 4 rows, rebuild snapshot byte-identical,
  freeze contained, publish observed, 503 fail-closed, stack healthy (6/6), zero leftover sandboxes.
- Regressions: Phase 1 **22/22**, Phase 2 **25/25**, Phase 3 **32/32**, Phase 4 **32/32**.
  Phase 3's fail-closed probe originally assumed contest-service didn't exist (503 by absence);
  with Phase 5 live it correctly got 403 for an unknown contest, so the probe now stops
  contest-service for the check and restores it — same intent, valid in both worlds.

## Fixes made along the way

1. **Sandbox-leak assertion was substring-matching the compose worker.** Docker's name filter
   `judge-` also matches `docker-judge-worker-1`, so `forkBombIsContainedByPidsLimit` failed with
   the live stack running. Fixed the Phase 4 test to count only names *starting* `/judge-`
   (sandbox containers are `judge-<jobId>-compile|run-N`).
2. **Internal-secret failures are 403, not 401.** `InternalSecretFilter` returns 403 by design;
   new tests initially asserted 401. Aligned tests with the existing contract.
3. **Feign's `RetryableException` has no `(long, String, HttpMethod, Request)` constructor** in
   this version — used `(int, String, HttpMethod, Long, Request)` for the connection-refused mock.

## Deliberate simplifications (honest list)

All approved as a batch before building (ADR-18):
- Rebuild replays the **mirror only**; full recompute from submission history (Postgres-loss
  scenario) is future work and would need a history endpoint on submission-service.
- Tiebreak on equal solves+penalty is **userId ascending**, not last-solve-time (would need a
  column + ordering guarantees).
- Standings rows carry **userId only**; username enrichment lands with Phase 6's SSE edge.
- Internal paths are `/internal/leaderboard/...` (spec wrote `/api/internal/...`) so the existing
  secret filter guards them; rebuild additionally requires an ADMIN JWT.
- `per_problem.attempts` counts **penalized wrong attempts** before first AC, not all submissions.
- Rebuild's DEL-then-ZADD is not atomic; it's an admin repair operation, and the version bump +
  publish tell consumers a new snapshot exists.
- Live reads merge `perProblem` from the mirror (one indexed query) rather than duplicating JSON
  into Redis; rank/score order comes from the ZSET.

## Interview notes — 5 likely questions

1. **Why is the window check synchronous and fail-closed while standings are eventual?**
   Admission to a contest is a correctness decision (strong consistency, 2s Feign, 503 on
   doubt — ADR-09); a leaderboard a second stale costs nothing (outbox + at-least-once +
   idempotent consumer).
2. **How do you get exactly-once scoring from at-least-once delivery?**
   `processed_events` PK insert in the same tx as the standings mutation: redelivery inserts 0
   rows → skip. The ledger and the effect commit atomically; Redis is a derived cache repaired
   by rebuild.
3. **Why commit Postgres before touching Redis, and ack even if Redis fails?**
   The mirror is the source of truth. Nack-after-commit would redeliver, hit the ledger, and
   skip — the Redis write would never be retried anyway. Log + rebuild is the honest repair path.
4. **How does freeze work without a snapshot copy?**
   Skip ZSET writes during the freeze window — the ZSET freezes itself. Updates keep landing in
   the mirror; a dirty flag triggers replay on the first read after the contest ends.
5. **Why exclude CE and SYSTEM_ERROR from the penalty?**
   ICPC rules don't penalize compile errors, and a SYSTEM_ERROR is our fault, not the
   contestant's. The event needed a `status` field to tell WA from CE — `accepted:boolean`
   alone couldn't express it.