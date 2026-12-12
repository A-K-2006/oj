# Phase 2 — problem-service + versioned test sets in MinIO

## What was built

```
problem-service/                     # com.onlinejudge.problem  (port 8083, problems_db)
├── domain/                          # Problem, Tag, TestSet, TestCase, Difficulty, ComparisonMode
├── repo/                            # JPA repositories; Specification-based list filtering
├── service/
│   ├── ProblemService               # create/update (ADMIN), detail-by-slug, filtered list,
│   │                                # internal metadata for submission/worker phases
│   ├── TestSetService               # upload pipeline: parse → objects to MinIO → DB tx
│   │                                # (deactivate old, insert version + per-case rows) → evict
│   ├── TestSetZipParser             # in-memory zip validation (see security notes below)
│   └── ProblemCache                 # cache-aside Redis, TTL 5min, fails open to DB reads
├── storage/                         # MinioClient config + TestStorage (bucket auto-create)
├── api/                             # public: list/detail; ADMIN: create/edit/upload/history;
│   └── InternalProblemController    # /internal/** (shared-secret): problem + test-set metadata
└── db/migration/V1__init.sql        # problems, tags, problem_tags, test_sets, test_cases

common/ (additions)                  # AuthContextHolder.requireAdmin(), TokenUtils.sha256Hex(byte[])
docker/                              # + minio (S3 object store), + problem-service, + problems_db
scripts/verify-phase2.sh             # live exit-gate probe
```

Test bytes live in MinIO at `problems/{problemId}/v{n}/{ordinal}.in|.out`; Postgres holds
metadata only (keys + per-file SHA-256 + set-level manifest checksum). A problem has exactly
one **active** test set; re-upload creates version n+1 and deactivates the old row in the same
transaction. Old submissions will keep judging against the set they were submitted with
(the Phase 3 job payload pins `testSetId`).

## How to run

```bash
cd judge-parent/docker
docker compose up --build -d        # postgres + redis + minio + user + auth + problem
curl localhost:8083/actuator/health # {"status":"UP"}
```

**Pre-existing pgdata volume gotcha:** `docker/postgres-init/01-create-dbs.sh` only runs on an
empty data volume. If the volume predates Phase 2, create the DB once by hand:

```bash
docker exec docker-postgres-1 psql -U judge -d postgres -c "CREATE DATABASE problems_db"
```

## How to verify

```bash
mvn verify                        # unit + Testcontainers (Postgres + Redis + MinIO per service)
bash scripts/verify-phase2.sh     # live exit gate against the compose stack
bash scripts/verify-phase1.sh     # Phase 1 regression gate
```

The Phase 2 gate asserts: ADMIN create (201), zip upload v1 (201, version=1, numTests=2),
samples served from MinIO byte-for-byte, v2 upload → v2 active / v1 deactivated, internal
metadata points at v2, **per-file SHA-256 recomputed from raw MinIO bytes via `mc cat`**,
USER upload rejected (403), unpaired zip rejected (400), tag+difficulty filter finds the problem.

## Measured results (2026-12-01)

- `mvn verify`: **27 tests, 0 failures** — common 5, user-service 5, auth-service 7,
  problem-service 10 (7 zip-parser unit + 3 Testcontainers flows against real Postgres,
  Redis **and MinIO**). BUILD SUCCESS, 56.9 s wall clock.
- Live Phase 2 gate: **25 passed, 0 failed** — including MinIO input/output bytes matching
  metadata SHA-256 when read directly from object storage (not through the service).
- Phase 1 regression gate: **22 passed, 0 failed** (rotation/reuse/revocation/reset flows intact).
- All three service images built from multi-stage Dockerfiles, running as non-root uid 10001.

## Environment fixes made along the way

- **Upstream `minio/minio` and `minio/mc` were deleted from Docker Hub** (community edition
  withdrawn; repo-level 404). Swapped to `bitnamilegacy/minio:2025.7.23-debian-12-r5` — the
  same MinIO server packaged by Bitnami, frozen at 2025.7.23 but pullable. No application-code
  change: the MinIO Java client speaks plain S3. Differences handled: data dir
  `/bitnami/minio/data`, image runs as uid 1001, and it **bundles `mc`**, which the gate uses
  in place of the vanished `minio/mc` image.
- `mc` inside that image needs `MC_CONFIG_DIR=/tmp/mc` (default `HOME=/` is unwritable for
  uid 1001, so alias config creation silently fails and `mc cat` returns empty bytes).
- Gate network detection now inspects the minio container instead of grepping `*_default` —
  the grep picked an unrelated project's network (`chat-app_default`) where `minio` doesn't
  resolve. This produced a *false failure* (empty-byte hash) while the data was actually fine.
- Two test bugs fixed (product code was correct): the duplicate-ordinal test tried to write
  identical entry names through `ZipOutputStream`, which rejects them itself — now duplicates
  the ordinal via `01.in` vs `1.in` (distinct names, same parsed ordinal); the cache-invalidation
  test captured the wrong problem's id (the HARD one) for its PUT, so the EASY cache key was
  legitimately never evicted.

## Deliberate simplifications (honest list)

- **Concurrent uploads race on version number.** Two simultaneous uploads both compute n+1;
  `UNIQUE(problem_id, version)` makes one fail with a 500 instead of corrupting data. Correct
  but unfriendly; a retry or `SELECT … FOR UPDATE` on the problem row would fix it. Admin-only
  endpoint, low traffic — flagged, not hidden.
- **Objects first, DB pointer second.** A crash between the two leaves orphan MinIO objects
  (harmless, unreferenced) but never a DB row pointing at missing bytes. No orphan-GC job yet.
- **Cache eviction runs inside the write transaction, before commit.** A concurrent read in
  that window can re-cache the old value; the 5-minute TTL bounds the staleness. Evict-after-
  commit (or delayed double-delete) is the tighter design.
- List-cache eviction SCANs `problem:list:*` and deletes — fine at this key count; KEYS would
  block Redis, which is why SCAN is used.
- Samples are fetched from MinIO on every uncached detail read (two GETs per sample). Cached
  with the detail response, so hot paths don't hit MinIO.
- Comparison modes are EXACT/TOKEN only; custom checkers/special judge are an approved cut
  (ADR). Admin bootstrap in dev is a direct SQL role update — no admin registration path.
- The bitnamilegacy MinIO image receives no security updates. Acceptable for a local dev
  stack; production would pin a maintained S3-compatible store (the client code is agnostic).

## Interview notes — 5 likely questions

**1. Why object storage for test bytes instead of Postgres?**
Test sets are write-once, read-many blobs up to 32 MB — exactly the workload Postgres is bad
at: BLOBs bloat the heap, blow up WAL and backups, and get vacuumed/copied on every replica.
MinIO (S3) stores bytes cheaply with erasure coding and lets judge workers fetch test cases
directly without touching the service or its DB. Postgres keeps only metadata: keys, sizes,
hashes, version, active flag — small, indexable, transactional. The DB row is a *pointer*;
the checksum chain is what makes the pointer trustworthy.

**2. Walk me through the upload pipeline and its failure modes.**
Parse and validate the zip fully in memory → write every .in/.out to MinIO under
`problems/{id}/v{n}/` → one DB transaction: deactivate old versions, insert the new test_set
and its test_cases with per-file SHA-256 → evict the Redis cache. Ordering matters: objects
first means a crash leaves orphans (unreferenced bytes, harmless) rather than a live test set
pointing at missing objects — the failure mode that would break judging. The reverse order
would need a saga/compensation to clean up dangling rows. Within the DB step, version switch
is atomic: readers see either the old active set or the new one, never zero or two.

**3. What do the checksums protect against?**
Each test case stores SHA-256 of its input and output bytes; the set stores a manifest hash
(`sha256 over "ordinal:inHash:outHash" lines`). The Phase 4 worker recomputes hashes after
downloading from MinIO, so silent corruption, a truncated upload, or a wrong-object mixup
fails the judge run loudly instead of producing wrong verdicts. The exit gate proves the
chain end-to-end by reading raw bytes out of MinIO with `mc cat` and recomputing — it never
trusts the service's own report. SHA-256 suffices because this is integrity against accidents
and substitution by someone who already has write access to the bucket, not a signature.

**4. How is the zip upload hardened?**
Three layers. (a) Zip-slip is structurally impossible: entries are never extracted to disk —
names are matched against `^\d{1,3}\.(in|out)$` and bytes go straight into a map keyed by
ordinal, so `../../evil.sh` is rejected as an unexpected name, not sanitized. (b) Zip bombs:
per-entry cap 4 MB enforced *while streaming* (decompressed size, not the header), total cap
32 MB, max 100 tests. (c) Semantic validation: every .in needs its .out, ordinals contiguous
from 1, duplicates rejected — including zero-padded aliases like `01.in` colliding with `1.in`.
Multipart limits (32 MB file / 33 MB request) bound memory before parsing even starts.

**5. Why cache-aside, and what happens when Redis dies?**
Read: try Redis, miss → Postgres → populate with TTL 5 min. Write: update DB, evict detail
key + SCAN list keys. Every Redis call is wrapped so failures degrade to DB reads/writes —
the cache is an optimization, never a dependency (fail-open). Trade-offs accepted: a brief
stale-read window around eviction (bounded by TTL), and no cache stampede protection yet
(a hot problem expiring under load sends concurrent readers to the DB; single-flight or
probabilistic early expiry is the Phase 7/9 refinement). Problem data is read-heavy and
tolerates seconds of staleness, which is what makes cache-aside the right fit versus
write-through or materialized views.
