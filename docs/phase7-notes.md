# Phase 7 — api-gateway + rate limiting + resilience

## What was built

**api-gateway (:8080, Spring Cloud Gateway / Netty — the only reactive service, ADR-01).**
All client traffic enters here; services keep their host ports for dev/gates but the edge is
the security boundary.

**Routing table** (`application.yml`, ordered): explicit routes per service, no catch-all
`/**` proxy. Public reads are exact-depth (`/api/problems`, `/api/problems/*`) so test-set
management paths can't leak anonymously; everything else under a service prefix requires
JWT (`metadata.auth: required`). `/internal/**` is blocked at the edge with a 404 before
any routing. Unknown paths 404 (no route).

**Edge JWT (`JwtAuthGlobalFilter`, order -100):**
- Strips client-supplied `X-User-Id` / `X-User-Role` on **every** route first — downstream
  services trust these headers unconditionally (gateway-network model), so a spoofed header
  must never survive, even on public routes.
- Valid Bearer → re-adds identity from the JWT claims; invalid/expired token → 401 even on
  public routes; missing token on `auth: required` → 401 `ApiResponse` with trace id.
- SSE routes (`auth: sse`) skip the JWT requirement: the single-use stream token in the
  query string is the credential (Phase 6 model), validated by notification-service.

**Rate limiting (Redis token bucket, `RequestRateLimiter` on every routed path):**
- `UserOrIpKeyResolver`: authenticated requests key by `user:<id>`, anonymous by
  `ip:<remote-addr>`. **`X-Forwarded-For` is deliberately ignored** — client-controlled,
  would let anyone mint fresh buckets.
- `TieredRedisRateLimiter`: one stock limiter, two synthetic tier configs — users 20 req/s
  burst 40, anonymous 10 req/s burst 20. 429 with `X-RateLimit-*` headers when empty.

**Resilience (Resilience4j per-service circuit breakers):** count-based window 10, 50%
failure threshold, 10s open wait, 3 half-open probes. `fallbackUri: forward:/fallback`
returns 503 `SERVICE_UNAVAILABLE` `ApiResponse` with trace id. **TimeLimiter raised to 5s**
(stock default 1s would trip breakers on healthy slow calls). Breaker state observable via
`/actuator/metrics/resilience4j.circuitbreaker.state?tag=name:…&tag=state:open`.

**SSE passthrough:** the three stream routes set `metadata.response-timeout: -1` (the global
5s response timeout would kill every stream), no breaker, no buffering — Netty streams by
default. The 15s heartbeat keeps streams alive through the edge.

**Trace (`TraceGlobalFilter`, order -200):** honors inbound `X-Trace-Id` or mints a UUID,
forwards it downstream, echoes it to the client. Downstream services echo the header too, so
a `beforeCommit` callback collapses the merged response headers to a single value (found by
the live gate: duplicated header on proxied responses).

## How to run

```bash
docker compose -f docker/docker-compose.yml up --build -d   # gateway on :8080
```

## How to verify

```bash
mvn verify                      # 117 tests (18 new gateway tests)
bash scripts/verify-phase7.sh   # live gate (needs judge images + running stack)
```

The gate drives everything through :8080: edge auth negatives, identity-spoof attempts
(incl. spoofed ADMIN blocked from problem creation), internal-path block, trace propagation,
problem + test-set + submit + verdict end-to-end, SSE stream-token flow with heartbeat
observed past the 5s timeout, **429 under parallel flood** (60 anon / 80 authed requests),
user tier outlasting anon, and **breaker OPEN measured via actuator gauge after
`docker compose stop leaderboard-service`**, 12/12 calls on the 503 fallback, then
half-open recovery and CLOSED gauge after restart.

## Results (measured 2026-12-11)

- Gateway tests: 18/18 (integration vs real Redis + stub upstream incl. breaker-open and
  SSE no-buffering/no-timeout proofs; unit: key resolver, tier config).
- Live gate: **36/36** — anon flood 41×429/60 (burst 19 served), user flood 20×429/80
  (60 served > anon), breaker OPEN gauge 1 → CLOSED gauge 1 after recovery, full stack 8/8.
- Regressions: gates 1–6 re-run live, 22/22 + 25/25 + 32/32 + 32/32 + 52/52 + 37/37.
  (Gate 6 first attempt hit a Docker port-range race after scale-down — notification bound
  to 8088 instead of 8087; fixed with stop + 5s + start, re-run clean. Not a code issue.)
