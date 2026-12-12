# Phase 6 — notification-service + SSE

## What was built

**notification-service (:8087, `notifications_db`)** — the single SSE edge (ADR-03). Three
streams, one set of machinery:

| stream | events | id / resume | close |
|---|---|---|---|
| `GET /api/submissions/{id}/events?token=` | `status`, final `verdict{final:true}` | `submission_events.seq`; Last-Event-ID → keyset replay then live | after final; snapshot-on-connect if already final |
| `GET /api/users/me/events?token=` | `notification` | per-user `notifications.seq`; DB replay | stays open |
| `GET /api/contests/{id}/standings/stream?token=` | `standings` (rows incl **username**), `freeze`/`unfreeze` markers | standings version; resume = fresh snapshot | contest end + 60s grace |

All streams: `retry: 3000`, `:hb` comment every 15s (configurable), **cap 5 emitters/user**
(oldest evicted with a `bye` event), cleanup on timeout/error/completion, `bye` on shutdown.
Micrometer gauge `sse.emitters.active` exposed via actuator.

**Auth (ADR-02):** stream identity comes ONLY from the single-use token — `GETDEL
sse:token:{sha256(token)}` (issued by auth-service since Phase 1, 30s TTL). Headers/Bearer are
ignored on stream endpoints: `X-User-Id` is trusted by the common filter for the gateway model
and would be spoofable on the host-mapped port. Ownership enforced at registration (submission
owner / self / any-user-for-standings). REST fallback (`GET /api/users/me/notifications?afterSeq=`,
`POST …/{id}/read`) keeps the JWT model.

**Feed path:** submission-service outbox → `notifications-queue` → consumer persists
VERDICT_READY (`notifications.id = eventId` = idempotency ledger; per-user seq = maxSeq+1 with
3× conflict-retry) → `PUBLISH sse:submission:{id}` + `sse:user:{userId}`. Every instance
pattern-subscribes Redis `sse:*` and delivers to local emitters only (ADR-04: at-most-once
pub/sub, DB replay covers gaps). Standings: Phase 5's `sse:contest:{id}` `{contestId,version,frozen}`
→ one live-snapshot fetch per message per instance (dedicated executor, never the subscriber
thread) → username enrichment (batch `GET /internal/users?ids=`, 60s TTL cache — usernames are
mutable) → version-dedup broadcast.

**Touches to existing services:**
- submission-service: `EventLog.append` returns seq; **STATUS_UPDATE on RUNNING** + enriched
  VERDICT_READY (seq + metrics) via the existing outbox; **REJECTED now notifies too** (was a
  gap — the stream would have hung forever); new `GET /internal/submissions/{id}/events` replay
  endpoint (userId + contestId + full event log).
- user-service: batch internal username lookup (cap 200).

## How to run

```bash
docker compose -f docker/docker-compose.yml up --build -d
# stale pgdata volume? create the new DB once:
docker exec docker-postgres-1 psql -U judge -c "CREATE DATABASE notifications_db"
```

## How to verify

```bash
mvn verify                      # 99 tests
bash scripts/verify-phase6.sh   # live gate (needs judge images + running stack)
```

The gate drives real submissions through the worker and reads SSE with `curl -N`: live
status + verdict + server-close, disconnect/resume with `Last-Event-ID` (only missed events
replayed), heartbeat observed, ownership/single-use-token negatives, REST list/mark-read,
standings snapshot + username + live update, freeze marker at the boundary, **2-instance
fan-out** (`--scale notification-service=2`, client on :8088 receives an event consumed on
:8087), cap-5 eviction, and the emitter gauge returning to 0.

## Measured results (2026-12-01)

- `mvn verify`: **99 tests, 0 failures** (4:45) — common 9, user 6, auth 7, problem 10,
  submission 13, worker 22, contest 8, leaderboard 14, **notification 10**.
- Live Phase 6 gate: **37/37** — resume after disconnect ✓, cross-instance fan-out ✓,
  heartbeat observed ✓ (the three exit-gate requirements), plus standings/username/freeze/
  cap/cleanup/token probes. First run was 36/37: the emitter-cleanup poll window (60s) was
  shorter than worst-case dead-client detection (~2×15s heartbeat cycles); the gauge did
  reach 0, window extended to 120s, re-run 37/37.
- Regressions: Phase 1 **22/22**, Phase 2 **25/25**, Phase 3 **32/32**, Phase 4 **32/32**,
  Phase 5 **52/52**. Phase 3's gate now also stops notification-service for its duration
  (a live consumer would drain notifications-queue before the mgmt-API assertions).

## Fixes made along the way

1. **REJECTED never notified** (found in design review): `markRejected` wrote an event but no
   outbox row — a rejected submission's SSE stream would hang open forever. Now emits
   VERDICT_READY.
2. **Outbox wire type mismatch**: the poller re-serializes payloads as generic Maps, so the
   AMQP `__TypeId__` is `LinkedHashMap` — a typed `@RabbitListener` parameter fails conversion.
   Consumer parses raw `Message` bytes instead.
3. **Exclusive consumer vs test drain**: `RabbitTemplate.receive()` uses `basicConsume`
   internally → `ACCESS_REFUSED` on a queue with an exclusive consumer. Removed the drain;
   tests use fresh ids.
4. **SSE test client EOF blind spot**: `BufferedReader.ready()` is false at EOF, so a
   ready()-polling reader never observes stream close. Rewrote the test helper with a blocking
   reader thread (and a persistent frame cursor — `await` was rescanning from frame 0).
5. **Gate cleanup window too tight**: dead-client detection needs a failed heartbeat write
   (Tomcat notices a gone client only on write; first write after FIN can succeed → up to 2×15s
   cycles). The gauge did reach 0, just after the 60s poll; extended to 120s. No product leak.

## Deliberate simplifications (honest list)

Approved as a batch before building (ADR-19):
- Stream tokens stay **userId-only** (no scope binding); ownership is enforced per stream at
  registration. CONTEST_START notifications deferred (needs a contest outbox + scheduler).
- SSE machinery lives **in notification-service**, not common — single edge, no heartbeat
  scheduler instantiated in every service.
- **Exclusive consumption**: one instance persists notifications (auto-failover); per-user seq
  ordering is free. Fan-out to other instances is via Redis, not competing consumers.
- Freeze/unfreeze/end boundaries emit no Redis message — the heartbeat sweep detects flips
  lazily (≤15s lag) and closes streams at end + 60s grace. No per-contest schedulers to leak.
- Username cache TTL 60s (usernames mutable); lookup failure falls back to `user-<shortId>`
  so standings never block on user-service.
- `notifications.occurredAt` in SSE payloads is the persist time (`created_at`), not the
  original event time — the table has no occurred_at column per spec.
- Replay-then-live race closed by register-before-replay + seq dedup under a per-emitter lock;
  user stream dedups by notification id so residual reordering can't drop rows.

## Interview notes — 5 likely questions

1. **Why is SSE auth a single-use query-param token instead of a header?**
   EventSource can't set headers. A 30s-TTL, GETDEL-consumed, userId-bound token in the URL
   bounds leakage; the gateway routes SSE without JWT checks. Cookies were rejected (CSRF +
   cross-origin friction).
2. **How does resume work after a disconnect?**
   Last-Event-ID = seq. Keyset replay from the DB (submission_events / notifications), then
   rejoin live fan-out; the emitter is registered before replay and dedups on seq, so events
   arriving mid-replay are neither lost nor doubled. Standings resume is a fresh snapshot —
   standings are state, not a log.
3. **Why Redis pub/sub and not Streams for fan-out?**
   Pub/sub is at-most-once and fire-and-forget — exactly right when the DB is the durable log
   and reconnect replays gaps (ADR-04). Streams would add consumer-group state for no benefit.
4. **Why an exclusive Rabbit consumer?**
   Per-user seq must be monotonic and ordered; competing consumers across instances would race
   maxSeq+1 and could deliver out of order. Exclusive = one consumer with automatic failover;
   scale-out still works because fan-out is via Redis, and the persist work is trivial.
5. **How do you detect dead SSE clients?**
   There's no TCP event on disconnect — the next heartbeat write fails, which removes the
   emitter (up to ~2 heartbeat cycles). The gauge + cap-5 eviction bound the damage meanwhile;
   clients reconnect with Last-Event-ID and lose nothing.