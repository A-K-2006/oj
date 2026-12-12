# 2-minute system design walkthrough script

Say it out loud; ~280 words, 2 minutes at interview pace. Every number is measured
(provenance in `docs/phase9-notes.md` and `docs/resume-summary.md`).

---

**What it is (15 s).** A Codeforces-style online judge as 9 Spring Boot microservices. The two
hard problems it showcases: reliable async job orchestration, and executing untrusted code
safely.

**Submit path (30 s).** The gateway validates JWTs and applies tiered Redis token-bucket rate
limits — users and anonymous IPs get different budgets. Submission-service makes submits
idempotent with a unique user-plus-idempotency-key constraint, and writes the submission row
and an outbox row in one local transaction. A SKIP LOCKED poller publishes to RabbitMQ with
confirms — so a crash between write and publish can't lose a job; that's proven by a gate that
kills the service at exactly that point. Contest submissions ride a priority queue.

**Judging (30 s).** Stateless workers, prefetch 1, manual acks. Each run gets a fresh hardened
Docker sibling container: no network, read-only rootfs, pids/memory/CPU caps, all capabilities
dropped, seccomp, non-root user. Compile once, run per test, stop at first failure. Verdicts
map exit codes and resource signals — and infrastructure failures become SYSTEM_ERROR with
retry then DLQ, never a wrong-answer shown to the user.

**Verdict fan-out (25 s).** Results flow back through the same outbox pattern: submission
applies the verdict idempotently, notification-service pushes it over SSE — single-use stream
tokens because EventSource can't send headers, Last-Event-ID resume, Redis pub/sub so any
instance can reach any connected client, heartbeats and emitter caps so connections don't leak.
Leaderboard updates Redis sorted sets, throttled to one push per second.

**Ops and proof (20 s).** One traceId in JSON logs crosses HTTP and every queue hop;
Micrometer histograms feed Prometheus — with Docker service discovery, because static DNS
targets silently scrape only one replica of a scaled worker — and Grafana. Measured on my
hardware: ~1.4 verdicts/s per worker, the queue breakpoint at ~1.5 submits/s, 1.7× throughput
at two workers, and every one of 2,564 load-test submissions reached the correct verdict.
The SSE edge held 1,200 concurrent connections through the gateway with zero errors and zero
emitter leaks.

**Trade-offs I can defend (10 s).** Outbox over CDC, SSE over WebSockets, Docker flags over
nsjail, Compose over K8s, correlation IDs over a tracing backend — each is an ADR with the
alternative and the cost I accepted.
