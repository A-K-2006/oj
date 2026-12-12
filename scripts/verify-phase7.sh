#!/usr/bin/env bash
# Phase 7 exit gate: everything through the gateway (8080). 429 under flood (anon +
# user tiers), circuit breaker opens on dependency kill and recovers, edge JWT auth,
# identity-header spoof stripping, internal-path block, SSE passthrough (no buffering,
# heartbeat survives past the 5s response-timeout), trace-id propagation.
set -u

GW=http://localhost:8080
USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
LB_SVC=http://localhost:8086
BODY=/tmp/p7body
PASS=0
FAIL=0
STAMP=$(date +%s)
POSTGRES=$(docker ps -qf name=postgres | head -1)
COMPOSE="docker compose -f $(dirname "$0")/../docker/docker-compose.yml"
SSE_PIDS=()

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/p7body'))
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

register_login() { # direct to services: setup must not consume gateway rate budget
  post "$USER_SVC/api/users/register" "{\"email\":\"$1\",\"username\":\"$2\",\"password\":\"password123\"}" > /dev/null
  post "$AUTH_SVC/api/auth/login" "{\"email\":\"$1\",\"password\":\"password123\"}" > /dev/null
  jget data.accessToken
}

sse_open() { # $1=outfile $2=url $3=window-secs
  timeout "$3" curl -sN "$2" > "$1" 2>&1 &
  SSE_PIDS+=($!)
}

grep_check() { # $1=desc $2=file $3=pattern
  if grep -q "$3" "$2" 2>/dev/null; then
    check "$1" present present
  else
    check "$1" present absent
  fi
}

breaker_state() { # $1=state -> echoes 1 if that gauge is active for leaderboardService
  curl -s -m 2 "$GW/actuator/metrics/resilience4j.circuitbreaker.state?tag=name:leaderboardService&tag=state:$1" \
    | python3 -c 'import json,sys; print(int(json.load(sys.stdin)["measurements"][0]["value"]))' 2>/dev/null
}

AC_CODE='a,b=map(int,input().split())
print(a+b)'

echo "== Phase 7 gate: api-gateway + rate limit + resilience =="

for img in judge-cpp17 judge-java17 judge-python3; do
  docker image inspect "$img:latest" > /dev/null 2>&1 || { echo "missing $img — run scripts/build-judge-images.sh"; exit 1; }
done
check "gateway healthy" UP "$(health 8080)"

ADMIN_EMAIL="g7admin-$STAMP@example.com"
register_login "$ADMIN_EMAIL" "g7admin$STAMP" > /dev/null
docker exec "$POSTGRES" psql -U judge -d users_db -q -c "UPDATE users SET role='ADMIN' WHERE email='$ADMIN_EMAIL'" > /dev/null
ADMIN_TOKEN=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"password123\"}" > /dev/null; jget data.accessToken)
TOKEN_A=$(register_login "g7a-$STAMP@example.com" "g7a$STAMP")
TOKEN_B=$(register_login "g7b-$STAMP@example.com" "g7b$STAMP")
AUTH_A="Authorization: Bearer $TOKEN_A"
AUTH_ADMIN="Authorization: Bearer $ADMIN_TOKEN"

echo "-- edge auth --"
CODE=$(get "$GW/api/users/me")
check "auth-required route without token -> 401" 401 "$CODE"
check "401 body is ApiResponse UNAUTHORIZED" UNAUTHORIZED "$(jget error.code)"
CODE=$(get "$GW/api/users/me" -H "Authorization: Bearer garbage")
check "invalid token -> 401" 401 "$CODE"
CODE=$(get "$GW/api/users/me" -H "$AUTH_A")
check "valid JWT proxied to user-service" 200 "$CODE"
check "identity resolved from JWT" "g7a$STAMP" "$(jget data.username)"

echo "-- identity header spoofing --"
CODE=$(get "$GW/api/users/me" -H "$AUTH_A" -H 'X-User-Id: someone-else' -H 'X-User-Role: ADMIN')
check "spoofed headers do not impersonate" 200 "$CODE"
check "still the JWT user" "g7a$STAMP" "$(jget data.username)"
CODE=$(post "$GW/api/problems" '{"slug":"spoof","title":"x","statementMd":"x","difficulty":"EASY","timeLimitMs":1000,"memoryLimitKb":65536}' -H "$AUTH_A" -H 'X-User-Role: ADMIN')
check "spoofed ADMIN cannot create problem" 403 "$CODE"

echo "-- routing surface --"
CODE=$(get "$GW/internal/anything" -H "$AUTH_ADMIN")
check "internal paths blocked at edge" 404 "$CODE"
CODE=$(get "$GW/api/not-a-route")
check "unknown path not routed" 404 "$CODE"
CODE=$(get "$GW/api/problems")
check "public read without token" 200 "$CODE"

echo "-- trace propagation --"
TRACE=$(curl -s -o /dev/null -D - "$GW/api/problems" | tr -d '\r' | awk -F': ' 'tolower($1)=="x-trace-id"{print $2}')
[ -n "$TRACE" ] && check "trace id generated" yes yes || check "trace id generated" yes no
TRACE2=$(curl -s -o /dev/null -D - "$GW/api/problems" -H 'X-Trace-Id: gate7-fixed-id' | tr -d '\r' | awk -F': ' 'tolower($1)=="x-trace-id"{print $2}')
check "client trace id preserved" gate7-fixed-id "$TRACE2"

echo "-- end-to-end through the gateway --"
CODE=$(post "$GW/api/problems" "{\"slug\":\"g7-$STAMP\",\"title\":\"Gate Sum\",\"statementMd\":\"# Add\",\"difficulty\":\"EASY\",\"timeLimitMs\":1000,\"memoryLimitKb\":65536}" -H "$AUTH_ADMIN")
PROBLEM_ID=$(jget data.id)
check "admin creates problem via gateway" 201 "$CODE"
python3 - "$STAMP" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(f'/tmp/p7-{sys.argv[1]}.zip', 'w') as z:
    z.writestr('1.in', '1 2\n'); z.writestr('1.out', '3\n')
EOF
CODE=$(curl -s -o "$BODY" -w '%{http_code}' -X POST "$GW/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_ADMIN" -F "file=@/tmp/p7-$STAMP.zip" -F "sampleCount=1")
check "test-set upload via gateway" 201 "$CODE"
CODE=$(post "$GW/api/auth/login" "{\"email\":\"g7a-$STAMP@example.com\",\"password\":\"password123\"}")
check "login via gateway" 200 "$CODE"
PAYLOAD=$(python3 -c 'import json,sys; print(json.dumps({"problemId":sys.argv[1],"language":"PYTHON3","code":sys.argv[2]}))' "$PROBLEM_ID" "$AC_CODE")
CODE=$(post "$GW/api/submissions" "$PAYLOAD" -H "$AUTH_A" -H "Idempotency-Key: g7-$STAMP-$RANDOM")
check "submit via gateway" 202 "$CODE"
SUB_ID=$(jget data.id)
STATUS=TIMEOUT
for i in $(seq 1 90); do
  get "$GW/api/submissions/$SUB_ID" -H "$AUTH_A" > /dev/null
  STATUS=$(jget data.status)
  case "$STATUS" in PENDING|RUNNING) sleep 1;; *) break;; esac
done
check "AC verdict polled via gateway" AC "$STATUS"

echo "-- SSE passthrough (no JWT, stream token, no buffering) --"
CODE=$(post "$GW/api/auth/stream-token" '{}' -H "$AUTH_A")
check "stream-token via gateway" 200 "$CODE"
TOK=$(jget data.streamToken)
SSE1=/tmp/p7sse1-$STAMP
sse_open "$SSE1" "$GW/api/users/me/events?token=$TOK" 25
sleep 2
CODE=$(curl -s -m 3 -o /dev/null -w '%{http_code}' "$GW/api/users/me/events?token=bogus")
check "invalid stream token rejected through gateway" 401 "$CODE"
sleep 17
grep_check "heartbeat survives past 5s response-timeout" "$SSE1" ':hb'
CODE=$(post "$GW/api/auth/stream-token" '{}' -H "$AUTH_A")
TOK=$(jget data.streamToken)
SSE2=/tmp/p7sse2-$STAMP
sse_open "$SSE2" "$GW/api/submissions/$SUB_ID/events?token=$TOK" 10
sleep 4
grep_check "finished submission replays verdict via gateway" "$SSE2" 'event:verdict'
for pid in "${SSE_PIDS[@]}"; do wait "$pid" 2>/dev/null; done

echo "-- rate limiting: 429 under flood --"
REM=$(curl -s -o /dev/null -D - "$GW/api/contests" | tr -d '\r' | grep -ci 'x-ratelimit-remaining')
check "rate-limit headers present" 1 "$REM"
seq 1 60 | xargs -P 10 -I{} curl -s -o /dev/null -w '%{http_code}\n' "$GW/api/contests" > /tmp/p7anon-$STAMP
ANON_429=$(grep -c '^429$' /tmp/p7anon-$STAMP)
ANON_200=$(grep -c '^200$' /tmp/p7anon-$STAMP)
[ "$ANON_429" -gt 0 ] && check "anon flood produces 429 ($ANON_429/60)" yes yes || check "anon flood produces 429" yes no
[ "$ANON_200" -gt 0 ] && check "anon flood still serves burst ($ANON_200/60)" yes yes || check "anon flood still serves burst" yes no
seq 1 80 | xargs -P 10 -I{} curl -s -o /dev/null -w '%{http_code}\n' "$GW/api/users/me" -H "Authorization: Bearer $TOKEN_B" > /tmp/p7user-$STAMP
USER_429=$(grep -c '^429$' /tmp/p7user-$STAMP)
USER_200=$(grep -c '^200$' /tmp/p7user-$STAMP)
[ "$USER_429" -gt 0 ] && check "user flood produces 429 ($USER_429/80)" yes yes || check "user flood produces 429" yes no
[ "$USER_200" -gt "$ANON_200" ] && check "user tier outlasts anon ($USER_200 > $ANON_200)" yes yes || check "user tier outlasts anon ($USER_200 > $ANON_200)" yes no
sleep 3

echo "-- circuit breaker: kill dependency, observe OPEN, recover --"
START_ISO=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)-timedelta(minutes=10)).isoformat())')
END_ISO=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)+timedelta(minutes=50)).isoformat())')
post "$GW/api/contests" "{\"name\":\"Gate Breaker $STAMP\",\"startTime\":\"$START_ISO\",\"endTime\":\"$END_ISO\",\"freezeMinutes\":0,\"problemIds\":[\"$PROBLEM_ID\"]}" -H "$AUTH_ADMIN" > /dev/null
C1=$(jget data.id)
CODE=$(get "$GW/api/contests/$C1/standings/live" -H "$AUTH_ADMIN")
check "standings/live healthy before kill" 200 "$CODE"
$COMPOSE stop leaderboard-service > /dev/null 2>&1
FALLBACKS=0
for i in $(seq 1 12); do
  CODE=$(get "$GW/api/contests/$C1/standings/live" -H "$AUTH_ADMIN")
  [ "$CODE" = 503 ] && FALLBACKS=$((FALLBACKS + 1))
done
check "all 12 calls hit 503 fallback" 12 "$FALLBACKS"
check "fallback body is SERVICE_UNAVAILABLE" SERVICE_UNAVAILABLE "$(jget error.code)"
check "breaker gauge reports OPEN" 1 "$(breaker_state open)"
$COMPOSE start leaderboard-service > /dev/null 2>&1
for i in $(seq 1 60); do
  [ "$(health 8086)" = UP ] && break
  sleep 2
done
check "leaderboard healthy again" UP "$(health 8086)"
sleep 11
RECOVERED=0
for i in $(seq 1 5); do
  CODE=$(get "$GW/api/contests/$C1/standings/live" -H "$AUTH_ADMIN")
  [ "$CODE" = 200 ] && RECOVERED=$((RECOVERED + 1))
  sleep 1
done
[ "$RECOVERED" -ge 3 ] && check "half-open probes succeed ($RECOVERED/5)" yes yes || check "half-open probes succeed ($RECOVERED/5)" yes no
check "breaker gauge reports CLOSED" 1 "$(breaker_state closed)"

HEALTHY=0
for p in 8080 8081 8082 8083 8084 8085 8086 8087; do
  [ "$(health "$p")" = UP ] && HEALTHY=$((HEALTHY + 1))
done
check "full stack healthy at end" 8 "$HEALTHY"

echo
echo "== RESULT: $PASS passed, $FAIL failed =="
[ "$FAIL" -eq 0 ]
