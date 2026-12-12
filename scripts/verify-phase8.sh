#!/usr/bin/env bash
# Phase 8 exit gate: Grafana panels live (provisioned datasource + dashboard, every panel
# query answered through Grafana), Prometheus scraping all 10 targets, JSON logs carrying
# one traceId across HTTP -> RabbitMQ -> worker -> verdict -> notification, custom metrics
# incrementing on real traffic (submissions, verdicts, SSE deliveries, 429s).
set -u

GW=http://localhost:8080
USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
PROB_SVC=http://localhost:8083
SUB_SVC=http://localhost:8084
PROM=http://localhost:9090
GRAF=http://localhost:3000
BODY=/tmp/p8body
PASS=0
FAIL=0
STAMP=$(date +%s)
TRACE="p8trace-$STAMP"
POSTGRES=$(docker ps -qf name=postgres | head -1)
SSE_PIDS=()

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/p8body'))
for k in sys.argv[1].split('.'):
    d = d[int(k)] if isinstance(d, list) else d[k]
print(str(d).lower() if isinstance(d, bool) else d)
EOF
}

check() {
  local desc="$1" expected="$2" actual="$3"
  if [ "$expected" = "$actual" ]; then
    PASS=$((PASS + 1)); printf 'PASS  %-55s (%s)\n' "$desc" "$actual"
  else
    FAIL=$((FAIL + 1)); printf 'FAIL  %-55s expected [%s], got [%s]\n' "$desc" "$expected" "$actual"
  fi
}

post() { local url="$1" data="$2"; shift 2; curl -s -o "$BODY" -w '%{http_code}' -X POST "$url" -H 'Content-Type: application/json' -d "$data" "$@"; }
get() { local url="$1"; shift; curl -s -o "$BODY" -w '%{http_code}' "$url" "$@"; }
health() { curl -s -m 2 "http://localhost:$1/actuator/health" | python3 -c 'import json,sys; print(json.load(sys.stdin)["status"])' 2>/dev/null; }

# instant query -> first value or empty
pval() {
  curl -s -m 5 "$PROM/api/v1/query" --data-urlencode "query=$1" \
    | python3 -c 'import json,sys
d = json.load(sys.stdin)
r = d["data"]["result"]
print(r[0]["value"][1] if r else "")' 2>/dev/null
}

# instant query through GRAFANA's datasource proxy -> series count (proves panels live)
gcount() {
  curl -s -m 5 -G "$GRAF/api/datasources/proxy/uid/prometheus/api/v1/query" --data-urlencode "query=$1" \
    | python3 -c 'import json,sys
d = json.load(sys.stdin)
print(len(d["data"]["result"]) if d.get("status") == "success" else -1)' 2>/dev/null
}

log_has_trace() { # $1=container $2=trace -> present/absent
  if docker logs "$1" 2>&1 | grep -q "\"traceId\":\"$2\""; then echo present; else echo absent; fi
}

register_login() {
  post "$USER_SVC/api/users/register" "{\"email\":\"$1\",\"username\":\"$2\",\"password\":\"password123\"}" > /dev/null
  post "$AUTH_SVC/api/auth/login" "{\"email\":\"$1\",\"password\":\"password123\"}" > /dev/null
  jget data.accessToken
}

AC_CODE='a,b=map(int,input().split())
print(a+b)'

echo "== Phase 8 gate: observability (Prometheus + Grafana + JSON traces) =="

for img in judge-cpp17 judge-java17 judge-python3; do
  docker image inspect "$img:latest" > /dev/null 2>&1 || { echo "missing $img — run scripts/build-judge-images.sh"; exit 1; }
done

echo "-- observability infra up --"
curl -s -m 3 "$PROM/-/healthy" | grep -q Healthy && check "prometheus healthy" yes yes || check "prometheus healthy" yes no
CODE=$(get "$GRAF/api/health")
check "grafana health endpoint" 200 "$CODE"
check "grafana database ok" ok "$(jget database)"
# worker boots after the 8 port-health checks; give scrapes time to reach 10/10
UP_TARGETS=0
for i in $(seq 1 24); do
  UP_TARGETS=$(curl -s -m 5 "$PROM/api/v1/targets" | python3 -c 'import json,sys; ts=json.load(sys.stdin)["data"]["activeTargets"]; print(sum(1 for t in ts if t["health"]=="up"))' 2>/dev/null)
  [ "$UP_TARGETS" = 10 ] && break
  sleep 5
done
check "all 10 scrape targets UP (9 services + rabbitmq)" 10 "$UP_TARGETS"

echo "-- provisioning --"
CODE=$(get "$GRAF/api/datasources")
check "datasources endpoint" 200 "$CODE"
check "prometheus datasource provisioned" prometheus "$(jget 0.uid)"
CODE=$(get "$GRAF/api/search?query=Overview")
check "dashboard provisioned" judge-overview "$(jget 0.uid)"

echo "-- setup: admin + problem + test set (direct, saves gateway budget) --"
ADMIN_EMAIL="g8admin-$STAMP@example.com"
register_login "$ADMIN_EMAIL" "g8admin$STAMP" > /dev/null
docker exec "$POSTGRES" psql -U judge -d users_db -q -c "UPDATE users SET role='ADMIN' WHERE email='$ADMIN_EMAIL'" > /dev/null
ADMIN_TOKEN=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"password123\"}" > /dev/null; jget data.accessToken)
TOKEN_A=$(register_login "g8a-$STAMP@example.com" "g8a$STAMP")
AUTH_A="Authorization: Bearer $TOKEN_A"
AUTH_ADMIN="Authorization: Bearer $ADMIN_TOKEN"
post "$PROB_SVC/api/problems" "{\"slug\":\"g8-$STAMP\",\"title\":\"Obs Sum\",\"statementMd\":\"# Add\",\"difficulty\":\"EASY\",\"timeLimitMs\":1000,\"memoryLimitKb\":65536}" -H "$AUTH_ADMIN" > /dev/null
PROBLEM_ID=$(jget data.id)
python3 - "$STAMP" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(f'/tmp/p8-{sys.argv[1]}.zip', 'w') as z:
    z.writestr('1.in', '1 2\n'); z.writestr('1.out', '3\n')
EOF
curl -s -o "$BODY" -w '%{http_code}' -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_ADMIN" -F "file=@/tmp/p8-$STAMP.zip" -F "sampleCount=1" > /dev/null

echo "-- one traceId across HTTP -> MQ -> worker -> verdict -> notification --"
SUB_BEFORE=$(pval 'sum(judge_submissions_total{outcome="accepted"})')
AC_BEFORE=$(pval 'sum(judge_execution_seconds_count{verdict="AC"})')
PAYLOAD=$(python3 -c 'import json,sys; print(json.dumps({"problemId":sys.argv[1],"language":"PYTHON3","code":sys.argv[2]}))' "$PROBLEM_ID" "$AC_CODE")
CODE=$(post "$GW/api/submissions" "$PAYLOAD" -H "$AUTH_A" -H "X-Trace-Id: $TRACE" -H "Idempotency-Key: g8-$STAMP-1")
check "submit via gateway with fixed trace id" 202 "$CODE"
SUB_ID=$(jget data.id)
STATUS=TIMEOUT
for i in $(seq 1 90); do
  get "$SUB_SVC/api/submissions/$SUB_ID" -H "$AUTH_A" > /dev/null
  STATUS=$(jget data.status)
  case "$STATUS" in PENDING|RUNNING) sleep 1;; *) break;; esac
done
check "AC verdict" AC "$STATUS"
check "submission-service logged trace (HTTP + verdict apply)" present "$(log_has_trace docker-submission-service-1 "$TRACE")"
check "judge-worker logged trace (MDC from MQ payload)" present "$(log_has_trace docker-judge-worker-1 "$TRACE")"
# the verdict->notification hop rides the outbox poller, so it can lag the AC status
NOTIF_TRACE=absent
for i in $(seq 1 30); do
  NOTIF_TRACE=$(log_has_trace docker-notification-service-1 "$TRACE")
  [ "$NOTIF_TRACE" = present ] && break
  sleep 1
done
check "notification-service logged trace (fan-out hop)" present "$NOTIF_TRACE"
docker logs docker-submission-service-1 2>&1 | grep "\"traceId\":\"$TRACE\"" | head -1 | grep -q '"message"' \
  && check "logs are JSON with message field" yes yes || check "logs are JSON with message field" yes no
sleep 6
SUB_AFTER=$(pval 'sum(judge_submissions_total{outcome="accepted"})')
AC_AFTER=$(pval 'sum(judge_execution_seconds_count{verdict="AC"})')
python3 -c "import sys; sys.exit(0 if float('${SUB_AFTER:-0}') > float('${SUB_BEFORE:-0}') else 1)" \
  && check "judge_submissions_total incremented" yes yes || check "judge_submissions_total incremented" yes no
python3 -c "import sys; sys.exit(0 if float('${AC_AFTER:-0}') > float('${AC_BEFORE:-0}') else 1)" \
  && check "judge_execution_seconds_count{verdict=AC} incremented" yes yes || check "judge_execution_seconds_count{verdict=AC} incremented" yes no

echo "-- metric surface present in Prometheus --"
for q in 'judge_execution_seconds_bucket' 'sse_emitters_active' 'rabbitmq_queue_messages_ready{queue="execution-queue"}' 'gateway_requests_seconds_count' 'resilience4j_circuitbreaker_state'; do
  N=$(gcount "$q")
  [ "${N:-0}" -gt 0 ] && check "panel query has series: ${q:0:40}" yes yes || check "panel query has series: ${q:0:40}" yes no
done

echo "-- SSE delivery metrics on live traffic --"
EV_BEFORE=$(pval 'sum(sse_events_delivered_total{kind="user"})')
CODE=$(post "$GW/api/auth/stream-token" '{}' -H "$AUTH_A")
TOK=$(jget data.streamToken)
SSE1=/tmp/p8sse-$STAMP
timeout 30 curl -sN "$GW/api/users/me/events?token=$TOK" > "$SSE1" 2>&1 &
SSE_PIDS+=($!)
sleep 7
EMITTERS=$(pval 'sse_emitters_active')
python3 -c "import sys; sys.exit(0 if float('${EMITTERS:-0}') >= 1 else 1)" \
  && check "sse_emitters_active >= 1 while connected" yes yes || check "sse_emitters_active >= 1 while connected ($EMITTERS)" yes no
PAYLOAD2=$(python3 -c 'import json,sys; print(json.dumps({"problemId":sys.argv[1],"language":"PYTHON3","code":sys.argv[2]}))' "$PROBLEM_ID" "$AC_CODE")
post "$GW/api/submissions" "$PAYLOAD2" -H "$AUTH_A" -H "Idempotency-Key: g8-$STAMP-2" > /dev/null
SUB2=$(jget data.id)
for i in $(seq 1 90); do
  get "$SUB_SVC/api/submissions/$SUB2" -H "$AUTH_A" > /dev/null
  S=$(jget data.status)
  case "$S" in PENDING|RUNNING) sleep 1;; *) break;; esac
done
sleep 7
grep -q 'event:notification' "$SSE1" && check "notification delivered through gateway SSE" yes yes || check "notification delivered through gateway SSE" yes no
EV_AFTER=$(pval 'sum(sse_events_delivered_total{kind="user"})')
python3 -c "import sys; sys.exit(0 if float('${EV_AFTER:-0}') > float('${EV_BEFORE:-0}') else 1)" \
  && check "sse_events_delivered_total incremented" yes yes || check "sse_events_delivered_total incremented" yes no
for pid in "${SSE_PIDS[@]}"; do wait "$pid" 2>/dev/null; done

echo "-- every dashboard panel answered through Grafana --"
PANEL_QUERIES=(
  'sum(rate(judge_submissions_total[1m])) by (outcome)'
  'rabbitmq_queue_messages_ready{queue="execution-queue"}'
  'histogram_quantile(0.95, sum(rate(judge_execution_seconds_bucket[5m])) by (le))'
  'sum(increase(judge_execution_seconds_count[5m])) by (verdict)'
  'sse_emitters_active'
  'sum(rate(sse_events_delivered_total[1m])) by (kind)'
  'sum(rate(gateway_requests_seconds_count{status="429"}[1m]))'
  'max(resilience4j_circuitbreaker_state{state="open"}) by (name)'
)
for q in "${PANEL_QUERIES[@]}"; do
  N=$(gcount "$q")
  [ "${N:--1}" -ge 0 ] && check "grafana answers: ${q:0:44}" yes yes || check "grafana answers: ${q:0:44}" yes no
done
P95=$(pval 'histogram_quantile(0.95, sum(rate(judge_execution_seconds_bucket[5m])) by (le))')
[ -n "$P95" ] && check "judge p95 computable from histogram ($P95 s)" yes yes || check "judge p95 computable from histogram" yes no

echo "-- 429 panel goes live under flood --"
seq 1 40 | xargs -P 10 -I{} curl -s -o /dev/null -w '%{http_code}\n' "$GW/api/contests" > /tmp/p8flood-$STAMP
grep -q '^429$' /tmp/p8flood-$STAMP && check "flood produced 429s" yes yes || check "flood produced 429s" yes no
# on a fresh gateway the 429 series first APPEARS with this burst; rate() cannot see a
# series appearing, only increments between two samples. Let a scrape land, then flood
# again so the panel query measures a real increase.
sleep 8
seq 1 40 | xargs -P 10 -I{} curl -s -o /dev/null -w '%{http_code}\n' "$GW/api/contests" > /tmp/p8flood2-$STAMP
grep -q '^429$' /tmp/p8flood2-$STAMP && check "second flood produced 429s" yes yes || check "second flood produced 429s" yes no
# scrape lag: the counter increment may need a couple of 5s scrapes to show in rate()
R429=0
for i in $(seq 1 24); do
  R429=$(pval 'sum(rate(gateway_requests_seconds_count{status="429"}[1m]))')
  python3 -c "import sys; sys.exit(0 if float('${R429:-0}') > 0 else 1)" && break
  sleep 5
done
python3 -c "import sys; sys.exit(0 if float('${R429:-0}') > 0 else 1)" \
  && check "429/s panel shows traffic ($R429)" yes yes || check "429/s panel shows traffic ($R429)" yes no

HEALTHY=0
for p in 8080 8081 8082 8083 8084 8085 8086 8087; do
  [ "$(health "$p")" = UP ] && HEALTHY=$((HEALTHY + 1))
done
check "full stack healthy at end" 8 "$HEALTHY"

echo
echo "== RESULT: $PASS passed, $FAIL failed =="
[ "$FAIL" -eq 0 ]
