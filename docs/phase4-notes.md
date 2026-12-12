# Phase 4 — judge-worker + Docker sandbox

## What was built

```
judge-worker/                        # com.onlinejudge.worker  (actuator-only :8090, NO database)
├── config/
│   ├── DockerConfig                 # docker-java (zerodep transport, API pinned 1.43),
│   │                                # seccomp profile loaded from docker/seccomp-judge.json
│   ├── LanguageRegistry             # languages.yml: image, source file, compile/run cmds,
│   │                                # artifact globs, time/memory multipliers (Java ×3/×2)
│   ├── WorkerRabbitConfig           # execution exchange/queue/binding/DLQ + results exchange,
│   │                                # JSON converter, manual-ack factory (prefetch 1)
│   └── ImageStartupCheck            # fail fast if a language image is missing
├── sandbox/SandboxRunner            # per-job volume + hardened sibling container lifecycle:
│                                    # create → tar copy-in → start → wall watchdog → copy-out
│                                    # → remove container + volume
├── service/
│   ├── JudgeService                 # fetch metadata + tests, SHA-256 verify against MinIO,
│   │                                # compile once, run per test, stop on first non-AC
│   ├── VerdictMapper / OutputComparator  # exit/OOM/timeout/flood → verdict; EXACT/TOKEN
│   └── VerdictPublisher             # RUNNING progress + final on verdict.practice|contest
├── messaging/ExecutionConsumer      # manual acks, in-flight dedup, already-final check,
│                                    # infra retry ≤3 (linear backoff) → SYSTEM_ERROR + DLQ
└── client/                          # problem metadata/test-sets, submission status (internal)

common/ (additions)                  # InternalTestSetMetadata, SubmissionStatusResponse,
                                     # RabbitNames.executionQueueArgs() (shared declarations)
submission-service/                  # + GET /internal/submissions/{id} (worker dedup check)
docker/
├── seccomp-judge.json               # moby v27.3.1 default + 47 unconditional denies
├── images/{cpp17,java17,python3}/   # gcc:13 / temurin-17-jdk / python:3.12-slim + `time`,
│                                    # /work chmod 1777 (volume inherits image dir perms)
└── compose: judge-worker            # docker.sock + seccomp mounts, no host port (scalable)
scripts/build-judge-images.sh        # one-time image build
scripts/verify-phase4.sh             # live gate: verdict matrix + abuse + scale-out
```

Sandbox flags per run container: `--network none`, `--read-only` rootfs, per-job volume at
`/work` (rw, exec), tmpfs `/tmp` (noexec), `--memory` = `--memory-swap` (limit × multiplier,
no swap), `--cpus 1`, `--pids-limit 64`, `--cap-drop ALL`, `no-new-privileges`, custom seccomp,
`--user 10001:10001`. Output capped at 1MB via `ulimit -f` (SIGXFSZ → PE); wall watchdog in
the worker (limit × multiplier + 500ms startup grace); CPU time + peak RSS parsed from
`/usr/bin/time -v`. Compile: 30s wall cap, 512MB, same hardening.

## How to run

```bash
bash scripts/build-judge-images.sh   # one-time (~1.5GB base pulls)
cd judge-parent/docker && docker compose up --build -d
docker inspect docker-judge-worker-1 --format '{{.State.Health.Status}}'   # healthy
```

No new database this phase — the stale-volume gotcha does not apply.

## How to verify

```bash
mvn verify                        # 64 tests; worker suite spawns REAL sandbox containers
bash scripts/verify-phase4.sh     # live gate (32 checks)
bash scripts/verify-phase1.sh && bash scripts/verify-phase2.sh && bash scripts/verify-phase3.sh
```

The Phase 4 gate submits through the real stack (submit → outbox → queue → worker → sandbox
→ verdict → submission status) and asserts every verdict: AC/WA/TLE/MLE/RE/CE/PE in Python,
AC in C++17 and Java 17, event log `PENDING,RUNNING,AC`. Abuse suite: fork bomb contained
(pids-limit) with all four services still healthy, network exfiltration → RE, host docker
socket read → RE, zero sandbox containers left behind. Scale-out: `--scale judge-worker=2`,
both healthy, an AC judged while scaled, scale back to 1.

Note: verify-phase3.sh now stops any running judge-worker for its duration (it verifies
submission-service in isolation with verdict injection) and restores it on exit.

## Measured results (2026-12-01)

- `mvn verify`: **64 tests, 0 failures** — common 9, user 5, auth 7, problem 10,
  submission 11, worker 22 (16 real-Docker integration + 6 unit). BUILD SUCCESS, 2:55 min.
- Live Phase 4 gate: **32 passed, 0 failed** (verdict matrix, abuse containment, scale-out).
- Regressions: Phase 1 **22/22**, Phase 2 **25/25**, Phase 3 **32/32**.
- Sandbox containers run as uid 10001; the worker itself runs as root in-container
  (docker.sock requirement — ADR-07 documents socket access as host-root-equivalent).

## Fixes made along the way (the debugging story)

- **Missing binding**: worker declared execution exchange + queue but no binding between
  them → jobs silently unroutable. Found via broker-side `list_bindings`, not app logs.
  Added `template.mandatory: true` so future routing gaps fail loudly.
- **Registry binding prefix**: `@ConfigurationProperties(prefix="judge.languages")` on a
  class with a `languages` field looks for `judge.languages.languages.*` → empty registry.
- **Dependency conflicts (surefire exit 99)**: commons-compress 1.28 needs lang3 > 3.14;
  1.26.2 needs commons-io ≥ 2.16, but transitive deps dragged io 2.5 / lang3 3.8.1 to the
  front of nearest-wins. The resulting `NoSuchMethodError` is an *Error*, sailed past
  `catch (Exception)` and killed the consumer thread → fork exit 99 with no test report.
  Pinned compress 1.26.2 + io 2.16.1 + lang3 3.14.0.
- **docker cp cannot see tmpfs under a read-only rootfs** (probe-verified both directions):
  switched `/work` to a per-job named volume (created before, removed after each job).
  Fresh volumes inherit the image dir's permissions → `chmod 1777 /work` in the images.
- **SIGXFSZ is signal 25 → exit 153**, not 152 (unit test caught it).
- **Fork bomb stderr overflow**: 64 tracebacks exceeded the 8KB `.err` copy cap, which
  threw instead of truncating → SYSTEM_ERROR on a contained abuse case. Copy-out now
  truncates excerpts (artifacts keep the strict cap).
- Worker needed the `judge.jwt` defaults because it component-scans common's security
  beans; exclusive `AnonymousQueue`s in tests are connection-bound → named test queues;
- Phase 3 gate adapted to the now-real worker (stop/restore) and its queue-inspection
  window widened (Phase 4 leaves real notifications at the queue head).

## Deliberate simplifications (honest list)

- **`/work` is a per-job disk volume, not tmpfs** — docker cp cannot address tmpfs mounts
  under a read-only rootfs. Volume removed after every job; `ulimit -f` (1MB/file) + the
  wall watchdog bound what untrusted code can write. `/tmp` remains tmpfs.
- **Seccomp = moby default + 47 unconditional denies** (ptrace, process_vm_*, kcmp,
  handle-based file access, new mount API, bpf, unshare/setns, time/host setters, module
  loading, …), not a hand-written allowlist — an allowlist risks false RE verdicts for
  Java/Python. Capability-gated syscalls in the default profile are already neutralized
  by cap-drop ALL. Approved approach.
- **Language images = official bases + `time`** (approved). gcc:13 is ~1.4GB; cold start
  ~100–300ms/test accepted, warm pool is an approved cut (Phase 9 measures cold start).
- EXACT compares after `stripTrailing()`; TOKEN compares whitespace token sequences.
  Custom checkers remain cut.
- Metrics: executionTimeMs = max CPU (user+sys) across executed tests; memoryUsedKb = max
  peak RSS. Stop-on-first-failure is config (`judge.sandbox.stop-on-first-failure`).
- SYSTEM_ERROR retries ≤3 with linear backoff, then a SYSTEM_ERROR verdict is published
  (submission never stuck PENDING) and the job parks in execution-dlq. Replay tooling is
  future work. Infra failures are never surfaced as WA.
- Dedup: per-worker in-flight set + already-final check via the new internal endpoint;
  cross-worker duplicate execution (crash + redelivery) is absorbed by submission-service's
  frozen-terminal state machine — re-judging is safe, just wasted work.
- Worker runs as root in-container for docker.sock; prod answer = dedicated judge hosts or
  rootless Docker/sysbox (ADR-07). The untrusted code never runs in the worker container.

## Interview notes — 5 likely questions

**1. Walk me through the sandbox threat model.**
Each mitigation maps to a concrete abuse, all probe-tested: fork bomb → `--pids-limit 64`
(fork fails with OSError, contained RE); memory bomb → memory cgroup with swap disabled
(OOM kill → MLE); infinite loop → CPU quota + worker-side wall watchdog (TLE); network
exfil → `--network none` (DNS fails → RE); host file read → no host mounts except the
job volume, rootfs read-only, uid 10001 (the docker socket simply isn't there); output
flood → `ulimit -f` 1MB (SIGXFSZ → PE) plus capped copy-out; privilege escalation →
cap-drop ALL + no-new-privileges + seccomp + non-root. Defense in depth, not a guarantee:
kernel escapes exist, which is why the honest answer names dedicated judge hosts /
gVisor / Firecracker as the prod hardening path, and why the worker's socket access is
flagged as root-equivalent rather than hidden.

**2. Why Docker sibling containers instead of isolate/nsjail or gVisor?**
isolate (Codeforces' tool) is faster to cold-start but fiddly cgroup-v1/setuid machinery;
gVisor/Firecracker add a user-space kernel or microVM — stronger isolation, heavier ops.
Docker flags give an enumerable, testable threat-model story with tooling I already run,
and the abuse suite proves each containment empirically. The accepted costs: socket =
host-root-equivalent (dedicated judge hosts in prod), ~100–300ms cold start per test
(images pre-pulled; warm pool documented as future work). It's a trade-off choice, not a
claim that Docker is a security boundary equal to a hypervisor.

**3. How does judging stay correct under at-least-once delivery?**
Manual acks, prefetch 1: a worker holds exactly one job; crash → unacked message redelivers
to another worker. Three dedup layers: in-flight set (same worker), already-final check via
submission-service's internal endpoint (skip re-judging finished work), and the frozen
terminal state machine (a duplicate verdict is a no-op even if re-judged). Infra failures
retry ≤3 with backoff, then publish SYSTEM_ERROR and park the job in the DLQ — a submission
never stays PENDING forever, and an infra problem is never reported as a wrong answer.
Verdict ordering per submission comes from one worker processing one job; the event log's
unique (submission, seq) is the backstop.

**4. How is each verdict decided, and why those signals?**
TLE: worker-side wall-clock watchdog (limit × language multiplier + startup grace) — wall
time is what the user experiences; CPU quota alone can't stop a sleeping loop. MLE: the
kernel's OOMKilled flag on the container state — authoritative, not inferred from exit 137
(which a plain `kill -9` also produces). PE: SIGXFSZ (exit 153) from `ulimit -f` or output
≥ cap — the flood is stopped at the filesystem layer, not by reading gigabytes into the
worker. RE: any other nonzero exit. CE: compile failure (stderr tail attached). AC/WA:
exit 0 + comparison (EXACT trailing-whitespace-tolerant, TOKEN whitespace-insensitive).
SYSTEM_ERROR: anything infra (docker/MinIO/checksum mismatch) — retried, never WA.
Checksums are verified against problem-service metadata before judging, so corrupted or
substituted test bytes fail loudly instead of producing wrong verdicts.

**5. How does this scale, and what did you actually measure?**
Workers are stateless (no DB): scale by adding consumers, not threads — prefetch 1 keeps
one job per worker because sandboxing is CPU-bound and oversubscribing cores distorts
timing verdicts. Queue depth is the scaling signal; locally demonstrated with
`docker compose up --scale judge-worker=2` (gate judges an AC while scaled, then scales
back), prod design = KEDA ScaledObject on RabbitMQ queue length (documented, not deployed —
approved cut). The priority queue interacts cleanly: contest jobs (10) jump practice (0)
under backlog regardless of worker count. Phase 9 adds the k6 sustained-rate run with
p95/breakpoint write-up; cold-start cost is measured there, warm pool remains future work.
