#!/usr/bin/env bash
# Phase 3 exit gate: idempotent submit -> outbox -> RabbitMQ priority queue -> verdict
# apply -> events + notification, PLUS the crash probe: kill submission-service between
# DB write and publish (broker down), restart, and prove the row still gets queued.
set -u

USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
PROB_SVC=http://localhost:8083
SUB_SVC=http://localhost:8084
MGMT=http://localhost:15672/api
BODY=/tmp/p3body
PASS=0
FAIL=0
STAMP=$(date +%s)
NETWORK=$(docker inspect docker-rabbitmq-1 --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')
POSTGRES=$(docker ps -qf name=postgres | head -1)

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/p3body'))
for k in sys.argv[1].split('.'):
    d = d[int(k)] if isinstance(d, list) else d[k]
print(str(d).lower() if isinstance(d, bool) else d)
EOF
}

check() {
  local desc="$1" expected="$2" actual="$3"
  if [ "$expected" = "$actual" ]; then
    PASS=$((PASS + 1)); printf 'PASS  %-58s (%s)\n' "$desc" "$actual"
  else
    FAIL=$((FAIL + 1)); printf 'FAIL  %-58s expected [%s], got [%s]\n' "$desc" "$expected" "$actual"
  fi
}

post() { local url="$1" data="$2"; shift 2; curl -s -o "$BODY" -w '%{http_code}' -X POST "$url" -H 'Content-Type: application/json' -d "$data" "$@"; }
get() { local url="$1"; shift; curl -s -o "$BODY" -w '%{http_code}' "$url" "$@"; }
sql() { docker exec "$POSTGRES" psql -U judge -d submissions_db -tAc "$1"; }
mgmt_get() { curl -s -u judge:judge "$MGMT$1"; }
mgmt_post() { curl -s -u judge:judge -H 'Content-Type: application/json' -X POST "$MGMT$1" -d "$2"; }

register_login() { # $1=email $2=username -> echoes access token
  post "$USER_SVC/api/users/register" "{\"email\":\"$1\",\"username\":\"$2\",\"password\":\"password123\"}" > /dev/null
  post "$AUTH_SVC/api/auth/login" "{\"email\":\"$1\",\"password\":\"password123\"}" > /dev/null
  jget data.accessToken
}

echo "== Phase 3 gate: submission-service + outbox + RabbitMQ =="

# This gate verifies submission-service in isolation with a worker stand-in (verdict
# injection). A real judge-worker would judge the submissions first, and a running
# notification-service (Phase 6+) would drain notifications-queue before the mgmt-API
# assertions — stop both for the duration and restore on exit.
WORKERS=$(docker ps -qf name=judge-worker)
NOTIFS=$(docker ps -qf name=notification-service)
ISOLATE="$WORKERS $NOTIFS"
if [ -n "${ISOLATE// /}" ]; then
  docker stop $ISOLATE > /dev/null
  trap 'docker start $ISOLATE > /dev/null' EXIT
fi

USER_TOKEN=$(register_login "sub3-${STAMP}@example.com" "sub3${STAMP}")
USER_B_TOKEN=$(register_login "sub3b-${STAMP}@example.com" "sub3b${STAMP}")
ADMIN_EMAIL="sub3admin-${STAMP}@example.com"
ADMIN_TOKEN=$(register_login "$ADMIN_EMAIL" "sub3admin${STAMP}")
docker exec "$POSTGRES" psql -U judge -d users_db -q -c "UPDATE users SET role='ADMIN' WHERE email='$ADMIN_EMAIL'" > /dev/null
ADMIN_TOKEN=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"password123\"}" > /dev/null; jget data.accessToken)
AUTH_HDR="Authorization: Bearer $ADMIN_TOKEN"
USER_HDR="Authorization: Bearer $USER_TOKEN"

CODE=$(post "$PROB_SVC/api/problems" "{\"slug\":\"sub3-${STAMP}\",\"title\":\"Gate Sum\",\"statementMd\":\"# Add\",\"difficulty\":\"EASY\",\"timeLimitMs\":1000,\"memoryLimitKb\":65536}" -H "$AUTH_HDR")
check "create problem (ADMIN)" 201 "$CODE"
PROBLEM_ID=$(jget data.id)
python3 - "$STAMP" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(f'/tmp/p3-{sys.argv[1]}.zip', 'w') as z:
    z.writestr('1.in', '1 2\n'); z.writestr('1.out', '3\n')
EOF
CODE=$(curl -s -o "$BODY" -w '%{http_code}' -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_HDR" -F "file=@/tmp/p3-$STAMP.zip" -F "sampleCount=1")
check "upload test set" 201 "$CODE"
SET_ID=$(jget data.id)

SUBMIT="{\"problemId\":\"$PROBLEM_ID\",\"language\":\"PYTHON3\",\"code\":\"print(sum(map(int,input().split())))\"}"
KEY="gate3-$STAMP"
CODE=$(post "$SUB_SVC/api/submissions" "$SUBMIT" -H "$USER_HDR")
check "submit without Idempotency-Key rejected" 400 "$CODE"
CODE=$(post "$SUB_SVC/api/submissions" "$SUBMIT" -H "$USER_HDR" -H "Idempotency-Key: $KEY")
check "submit accepted" 202 "$CODE"
check "initial status PENDING" PENDING "$(jget data.status)"
check "testSetId pinned at submit" "$SET_ID" "$(jget data.testSetId)"
SUB_ID=$(jget data.id)
CODE=$(post "$SUB_SVC/api/submissions" "$SUBMIT" -H "$USER_HDR" -H "Idempotency-Key: $KEY")
check "idempotent replay returns 200" 200 "$CODE"
check "replay returns original id" "$SUB_ID" "$(jget data.id)"
CODE=$(post "$SUB_SVC/api/submissions" "$SUBMIT" -H "$USER_HDR" -H "Idempotency-Key: burst-$STAMP")
check "rapid second submit cooldown 429" 429 "$CODE"

CODE=$(get "$SUB_SVC/api/submissions/$SUB_ID" -H "$USER_HDR")
check "owner can read submission" 200 "$CODE"
CODE=$(get "$SUB_SVC/api/submissions/$SUB_ID" -H "Authorization: Bearer $USER_B_TOKEN")
check "stranger gets 404" 404 "$CODE"
CODE=$(get "$SUB_SVC/api/submissions/$SUB_ID")
check "unauthenticated gets 401" 401 "$CODE"
CODE=$(get "$SUB_SVC/api/submissions?problemId=$PROBLEM_ID" -H "$USER_HDR")
check "history list contains submission" 200 "$CODE"
FOUND=$(python3 -c "import json;d=json.load(open('/tmp/p3body'));print(any(s['id']=='$SUB_ID' for s in d['data']['content']))")
check "history list content" True "$FOUND"
OWNER_ID=$(get "$SUB_SVC/api/submissions/$SUB_ID" -H "$USER_HDR" > /dev/null; jget data.userId)
CODE=$(get "$SUB_SVC/api/submissions?userId=$OWNER_ID" -H "$AUTH_HDR")
check "ADMIN can list any user's history" 200 "$CODE"
# Phase 5+: contest-service exists, so the fail-closed probe must actually take it down
# (pre-Phase-5 stacks have no container to stop and fail closed naturally)
CONTEST_C=$(docker ps -qf name=contest-service | head -1)
[ -n "$CONTEST_C" ] && docker stop "$CONTEST_C" > /dev/null
CODE=$(post "$SUB_SVC/api/submissions" "{\"problemId\":\"$PROBLEM_ID\",\"language\":\"PYTHON3\",\"code\":\"x\",\"contestId\":\"$(python3 -c 'import uuid;print(uuid.uuid4())')\"}" -H "Authorization: Bearer $USER_B_TOKEN" -H "Idempotency-Key: contest-$STAMP")
check "contest submit fail-closed 503 (contest-service down)" 503 "$CODE"
[ -n "$CONTEST_C" ] && docker start "$CONTEST_C" > /dev/null
# fresh user: user B is inside the submit cooldown from the contest check above
USER_C_TOKEN=$(register_login "sub3c-${STAMP}@example.com" "sub3c${STAMP}")
CODE=$(post "$SUB_SVC/api/submissions" "{\"problemId\":\"$(python3 -c 'import uuid;print(uuid.uuid4())')\",\"language\":\"PYTHON3\",\"code\":\"x\"}" -H "Authorization: Bearer $USER_C_TOKEN" -H "Idempotency-Key: unknown-$STAMP")
check "unknown problem 404" 404 "$CODE"

JOB_FOUND=False
for i in $(seq 1 10); do
  mgmt_post "/queues/%2F/execution-queue/get" '{"count":100,"ackmode":"ack_requeue_true","encoding":"auto"}' > "$BODY"
  JOB_FOUND=$(python3 -c "
import json
msgs = json.load(open('/tmp/p3body'))
print(any(json.loads(m['payload']).get('submissionId') == '$SUB_ID' for m in msgs))")
  [ "$JOB_FOUND" = True ] && break
  sleep 0.5
done
check "execution-queue holds job for submission" True "$JOB_FOUND"
JOB_PRIORITY=$(python3 -c "
import json
msgs = json.load(open('/tmp/p3body'))
print(next(m['properties'].get('priority', 0) for m in msgs if json.loads(m['payload']).get('submissionId') == '$SUB_ID'))")
check "practice job priority 0" 0 "$JOB_PRIORITY"

echo "-- crash probe: kill between DB write and publish --"
docker stop docker-rabbitmq-1 > /dev/null
CRASH_TOKEN=$(register_login "sub3crash-${STAMP}@example.com" "sub3crash${STAMP}")
CODE=$(post "$SUB_SVC/api/submissions" "$SUBMIT" -H "Authorization: Bearer $CRASH_TOKEN" -H "Idempotency-Key: crash-$STAMP")
check "submit while broker down still 202" 202 "$CODE"
CRASH_SUB_ID=$(jget data.id)
PENDING=$(sql "SELECT count(*) FROM outbox WHERE published_at IS NULL AND payload->>'submissionId'='$CRASH_SUB_ID'")
check "outbox row committed, unpublished" 1 "$PENDING"
docker kill docker-submission-service-1 > /dev/null
check "submission-service SIGKILLed" 0 "$?"
docker start docker-submission-service-1 > /dev/null
docker start docker-rabbitmq-1 > /dev/null
for i in $(seq 1 60); do
  s=$(curl -s -m 2 "$SUB_SVC/actuator/health" | python3 -c 'import json,sys; print(json.load(sys.stdin)["status"])' 2>/dev/null)
  [ "$s" = UP ] && break
  sleep 2
done
check "submission-service back UP" UP "$s"
PUBLISHED=0
for i in $(seq 1 30); do
  PUBLISHED=$(sql "SELECT count(*) FROM outbox WHERE published_at IS NOT NULL AND payload->>'submissionId'='$CRASH_SUB_ID'")
  [ "$PUBLISHED" = 1 ] && break
  sleep 1
done
check "crashed row published after restart" 1 "$PUBLISHED"
mgmt_post "/queues/%2F/execution-queue/get" '{"count":100,"ackmode":"ack_requeue_true","encoding":"auto"}' > "$BODY"
CRASH_QUEUED=$(python3 -c "
import json
msgs = json.load(open('/tmp/p3body'))
print(any(json.loads(m['payload']).get('submissionId') == '$CRASH_SUB_ID' for m in msgs))")
check "job reached execution-queue after crash" True "$CRASH_QUEUED"

echo "-- verdict injection (worker stand-in) --"
publish_verdict() { # $1=status $2=timeMs
  mgmt_post "/exchanges/%2F/results-exchange/publish" "{\"properties\":{\"delivery_mode\":2,\"content_type\":\"application/json\"},\"routing_key\":\"verdict.practice\",\"payload\":\"{\\\"jobId\\\":\\\"$SUB_ID\\\",\\\"submissionId\\\":\\\"$SUB_ID\\\",\\\"status\\\":\\\"$1\\\",\\\"executionTimeMs\\\":$2,\\\"memoryUsedKb\\\":4096,\\\"workerId\\\":\\\"gate-worker\\\",\\\"attempt\\\":1,\\\"traceId\\\":\\\"gate3\\\",\\\"finishedAt\\\":\\\"2026-12-01T00:00:00Z\\\"}\",\"payload_encoding\":\"string\"}" > "$BODY"
}
publish_verdict RUNNING 0
check "RUNNING verdict routed" true "$(jget routed)"
for i in $(seq 1 20); do
  get "$SUB_SVC/api/submissions/$SUB_ID" -H "$USER_HDR" > /dev/null
  [ "$(jget data.status)" = RUNNING ] && break
  sleep 0.5
done
check "status RUNNING applied" RUNNING "$(jget data.status)"
publish_verdict AC 123
check "AC verdict routed" true "$(jget routed)"
for i in $(seq 1 20); do
  get "$SUB_SVC/api/submissions/$SUB_ID" -H "$USER_HDR" > /dev/null
  [ "$(jget data.status)" = AC ] && break
  sleep 0.5
done
check "final status AC" AC "$(jget data.status)"
check "executionTimeMs recorded" 123 "$(jget data.executionTimeMs)"
EVENTS=$(sql "SELECT string_agg(status, ',' ORDER BY seq) FROM submission_events WHERE submission_id='$SUB_ID'")
check "event log PENDING,RUNNING,AC" "PENDING,RUNNING,AC" "$EVENTS"
NOTIF_FOUND=False
for i in $(seq 1 10); do
  mgmt_post "/queues/%2F/notifications-queue/get" '{"count":100,"ackmode":"ack_requeue_true","encoding":"auto"}' > "$BODY"
  NOTIF_FOUND=$(python3 -c "
import json
msgs = json.load(open('/tmp/p3body'))
print(any(json.loads(m['payload']).get('type') == 'VERDICT_READY' and json.loads(m['payload']).get('payload', {}).get('submissionId') == '$SUB_ID' for m in msgs))")
  [ "$NOTIF_FOUND" = True ] && break
  sleep 0.5
done
check "VERDICT_READY notification queued" True "$NOTIF_FOUND"

echo
echo "== RESULT: $PASS passed, $FAIL failed =="
[ "$FAIL" -eq 0 ]
