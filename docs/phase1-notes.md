# Phase 1 — common + user-service + auth-service

## What was built

```
judge-parent/
├── pom.xml                          # Boot 3.3.5, Spring Cloud 2023.0.3, Java 17 (release)
├── common/                          # com.onlinejudge.common
│   ├── api/ApiResponse              # {success, data, error{code,message}, traceId}
│   ├── exception/                   # ApiException + 400/401/403/404/409/503 subclasses
│   ├── web/                         # GlobalExceptionHandler, TraceIdFilter (MDC + X-Trace-Id),
│   │                                # InternalSecretFilter (guards /internal/**, fail-closed)
│   ├── security/                    # Role, AuthContext(+Holder), AuthContextFilter,
│   │                                # JwtService (Nimbus HS256), JwtProperties, TokenUtils
│   └── client/                      # shared Feign DTOs + InternalSecretRequestInterceptor
├── user-service/                    # com.onlinejudge.user  (port 8081, users_db)
│   ├── domain/ User, UserToken      # BCrypt cost 12; hashed single-use tokens
│   ├── service/ UserService, TokenService, DevMailbox (@Profile dev)
│   ├── api/ register, verify-email, password-reset/*, me, internal/authenticate, dev/tokens
│   └── db/migration/V1__init.sql
├── auth-service/                    # com.onlinejudge.auth  (port 8082, auth_db)
│   ├── domain/ RefreshToken         # hash-stored, family_id, rotation chain
│   ├── service/ AuthService         # login, refresh (atomic claim + reuse detection),
│   │                                # logout, revoke-all, stream-token (Redis SETEX 30s)
│   ├── client/ UserClient (Feign)   # + ErrorDecoder: 401→invalid credentials, else→503
│   └── db/migration/V1__init.sql
├── docker/                          # compose: postgres:16 (users_db+auth_db), redis:7, services
├── scripts/verify-phase1.sh         # live exit-gate probe
└── */Dockerfile                     # multi-stage maven→temurin-17-jre, non-root uid 10001
```

Environment note: host JDK is 21; everything compiles with `--release 17` and runs on
Temurin 17 images, matching the pinned stack.

## How to run

```bash
cd judge-parent/docker
docker compose up --build -d        # postgres + redis + user-service + auth-service
# wait ~20s for Spring Boot startup, then:
curl localhost:8081/actuator/health # {"status":"UP"}
curl localhost:8082/actuator/health
```

Dev-mode email (ADR-14): verification/reset tokens are logged and served by
`GET /api/dev/tokens?email=…&purpose=EMAIL_VERIFY|PASSWORD_RESET` (dev profile only).

## How to verify

```bash
# 1. unit + Testcontainers integration (real Postgres + Redis containers)
mvn verify

# 2. live exit gate against the compose stack
../scripts/verify-phase1.sh         # from docker/, or bash scripts/verify-phase1.sh from repo root
```

The gate script asserts HTTP codes for: register (201), duplicate (409), verify-email (200),
login (200), /users/me with JWT (200, emailVerified=true), refresh rotation (200, new token),
**reuse of rotated token (401) and family revocation (401)**, logout (200) then refresh (401),
stream-token (200) with a direct Redis TTL/value check (1–30s, bound to userId), password
reset (202→200) with old-password login rejected (401) and new-password login accepted (200),
and internal endpoint without secret (403).

## Measured results (2026-11-28)

- `mvn verify`: **17 tests, 0 failures** — common 5 (JWT unit), user-service 5 (4 unit +
  1 Testcontainers Postgres flow), auth-service 7 (Testcontainers Postgres + Redis).
  BUILD SUCCESS, 32.7 s wall clock on the final run.
- Live gate (`scripts/verify-phase1.sh` against `docker compose up --build`):
  **22 passed, 0 failed** — including reuse-of-rotated-token → 401, family revocation → 401,
  refresh-after-logout → 401, stream token verified directly in Redis (TTL=30 s, value bound
  to userId), old-password login → 401 after reset, internal endpoint without secret → 403.
- Both Docker images built from the multi-stage Dockerfiles and ran as non-root uid 10001.

Build fixes made along the way (environment, not product bugs):
- Docker 29 rejects API < 1.40; Boot-managed Testcontainers 1.19.x negotiates 1.32.
  Fixed with `testcontainers.version=1.20.4` **plus** surefire system property
  `api.version=1.43` (the `DOCKER_API_VERSION` env var is not read by docker-java).
- TestRestTemplate's default JDK HttpURLConnection cannot assert on 401 responses
  ("cannot retry due to server authentication") and cannot send PATCH; added `httpclient5`
  test-scope to both services.

## Deliberate simplifications (honest list)

- Password-reset → refresh revocation is a **best-effort sync Feign call**. If auth-service
  is down, revocation is lost (access tokens still die in 15 min; refresh lives 30 days).
  Phase 3's outbox pattern replaces this with a guaranteed event. This is the dual-write
  problem in miniature — flagged, not hidden.
- Refresh tokens snapshot the role at issue time; a role change takes effect at next login.
- Login does not require email verification yet (no phase consumes it until contests).
- One Postgres container hosts both logical DBs locally (ADR-09); prod = separate instances.
- Dev secrets live in application.yml defaults; prod overrides via env (compose sets them).

## Interview notes — 5 likely questions

**1. Why split user-service and auth-service when login needs the password hash?**
They own different domains: user-service owns identity data (profile, email, password
hash), auth-service owns session lifecycle (JWTs, refresh families, stream tickets).
auth-service never reads users_db — it calls `POST /internal/users/authenticate`, so BCrypt
policy (cost 12, timing equalization) lives in exactly one place. Trade-off: login
availability now depends on user-service; that's what the Phase 7 circuit breaker and
timeouts address. Alternatives rejected: shared database (breaks database-per-service and
couples schemas), replicating hashes into auth_db (two sources of truth for credentials).

**2. Walk me through refresh rotation and reuse detection.**
Each refresh token belongs to a *family* created at login. On refresh, the presented token
is atomically claimed (`UPDATE … SET revoked_at=now, replaced_by_id=new WHERE id=? AND
revoked_at IS NULL`) and a child token is issued in the same family. If someone presents an
already-revoked token, that means a token was replayed — either the thief or the legitimate
client is using a stale credential, and we can't tell which, so we revoke the **entire
family** and force re-login. The atomic claim also closes the race where two concurrent
refreshes with the same token would both mint children: exactly one UPDATE wins, the loser
triggers family revocation. Cost: a client that retries a refresh after a network timeout
can trip reuse detection and log the user out — security-first trade-off, mitigated by
single-flight refresh on the client.

**3. Why are refresh tokens hashed in the DB while access tokens are stateless JWTs?**
Different jobs. Access tokens are verified on every request by every service — a DB lookup
per request would melt; a signed JWT makes verification local and cheap. The price is a
revocation window bounded by the 15-minute TTL. Refresh tokens are the opposite: they're
used rarely (once per 15 min) and must be revocable server-side, so server state is required
anyway — and then an opaque random string + SHA-256 hash is simpler than a JWT. Hashing
means a database leak yields no usable credentials (same reasoning as password hashing,
minus BCrypt because these are high-entropy random tokens, not guessable passwords).

**4. Services trust an `X-User-Id` header — isn't that spoofable?**
Yes, from anywhere that can reach the service directly — which is why in production services
are only reachable through the gateway network, and the gateway overwrites those headers
after validating the JWT. The filter also accepts a Bearer JWT directly so Phase 1 is
testable without a gateway. Internal endpoints get defense in depth: a shared-secret header
compared in constant time, fail-closed when unconfigured. The honest answer names the
deployment invariant (network isolation) rather than pretending the header is
cryptographically safe.

**5. Password reset revokes sessions with a Feign call. What's wrong with that?**
It's a dual write: the password change commits in users_db, then a separate HTTP call tries
to revoke refresh tokens in auth_db. If the call fails, the systems diverge — a stolen
refresh token survives the password reset for up to 30 days. I catch and log the failure
today (documented simplification), and the fix is the Phase 3 transactional outbox: write
the revocation event in the same transaction as the password change, publish it
at-least-once, and make the consumer idempotent. Knowing *why* the current code is
temporarily acceptable (15-min access window, low traffic, explicit TODO) is the point.
