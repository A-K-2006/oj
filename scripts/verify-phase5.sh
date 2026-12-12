#!/usr/bin/env bash
# Phase 5 exit gate: ICPC scoring verified vs a hand-computed fixture through the real
# stack (submit -> worker -> verdict -> outbox -> leaderboard), freeze semantics, ZSET
# rebuild after data loss, coalesced SSE publish, and fail-closed contest window checks.
set -u

USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
PROB_SVC=http://localhost:8083
SUB_SVC=http://localhost:8084
CON_SVC=http://localhost:8085
LB_SVC=http://localhost:8086
BODY=/tmp/p5body
PASS=0
FAIL=0
STAMP=$(date +%s)
POSTGRES=$(docker ps -qf name=postgres | head -1)
REDIS=$(docker ps -qf name=redis | head -1)
SECRET_HDR="X-Internal-Secret: dev-internal-secret"
COMPOSE="docker compose -f $(dirname "$0")/../docker/docker-compose.yml"

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/p5body'))
for k in sys.argv[1].split('.'):
    d = d[int(k)] if isinstance(d, list) else d[k]
print(str(d).lower() if isinstance(d, bool) else d)
EOF
}

rows_json() {
  python3 - <<'EOF'
import json
d = json.load(open('/tmp/p5body'))
print(json.dumps(d['data']['rows'], sort_keys=True))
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
sql() { docker exec "$POSTGRES" psql -U judge -d submissions_db -tAc "$1"; }
lsql() { docker exec "$POSTGRES" psql -U judge -d leaderboard_db -tAc "$1"; }
csql() { docker exec "$POSTGRES" psql -U judge -d contests_db -tAc "$1"; }
uid() { docker exec "$POSTGRES" psql -U judge -d users_db -tAc "SELECT id FROM users WHERE email='$1'"; }
rcli() { docker exec "$REDIS" redis-cli "$@"; }
health() { curl -s -m 2 "http://localhost:$1/actuator/health" | python3 -c 'import json,sys; print(json.load(sys.stdin)["status"])' 2>/dev/null; }

register_login() {
  post "$USER_SVC/api/users/register" "{\"email\":\"$1\",\"username\":\"$2\",\"password\":\"password123\"}" > /dev/null
  post "$AUTH_SVC/api/auth/login" "{\"email\":\"$1\",\"password\":\"password123\"}" > /dev/null
  jget data.accessToken
}

mk_problem() { # $1=tag -> sets PROBLEM_ID
  post "$PROB_SVC/api/problems" "{\"slug\":\"g5-$1-$STAMP\",\"title\":\"Gate Sum $1\",\"statementMd\":\"# Add\",\"difficulty\":\"EASY\",\"timeLimitMs\":1000,\"memoryLimitKb\":65536}" -H "$AUTH_HDR" > /dev/null
  PROBLEM_ID=$(jget data.id)
  python3 - "$STAMP" "$1" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(f'/tmp/p5-{sys.argv[1]}-{sys.argv[2]}.zip', 'w') as z:
    z.writestr('1.in', '1 2\n'); z.writestr('1.out', '3\n')
EOF
  curl -s -o "$BODY" -w '%{http_code}' -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_HDR" -F "file=@/tmp/p5-$STAMP-$1.zip" -F "sampleCount=1" > /dev/null
}

submit_as() { # $1=token $2=problemId $3=code [$4=contestId] -> sets CODE / SUB_ID
  local payload
  payload=$(python3 -c 'import json,sys
d={"problemId":sys.argv[1],"language":"PYTHON3","code":sys.argv[2]}
if len(sys.argv)>3 and sys.argv[3]: d["contestId"]=sys.argv[3]
print(json.dumps(d))' "$2" "$3" "${4:-}")
  CODE=$(post "$SUB_SVC/api/submissions" "$payload" -H "Authorization: Bearer $1" -H "Idempotency-Key: g5-$STAMP-$RANDOM")
  SUB_ID=$(jget data.id 2>/dev/null || echo "")
}

wait_final() { # $1=subId $2=token -> echoes final status
  local s
  for i in $(seq 1 90); do
    get "$SUB_SVC/api/submissions/$1" -H "Authorization: Bearer $2" > /dev/null
    s=$(jget data.status)
    case "$s" in PENDING|RUNNING) sleep 1;; *) echo "$s"; return;; esac
  done
  echo TIMEOUT
}

wait_live_solved() { # $1=contestId $2=expected rows.0.solved
  local s
  for i in $(seq 1 30); do
    get "$LB_SVC/api/contests/$1/standings/live" > /dev/null
    s=$(jget data.rows.0.solved 2>/dev/null || echo "")
    [ "$s" = "$2" ] && return
    sleep 1
  done
}

minute_of() { # $1=submissionId -> whole minutes from contest start (clamped at 0)
  sql "SELECT GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (created_at - '$START_ISO'::timestamptz))/60))::int FROM submissions WHERE id='$1'"
}

AC_CODE='a,b=map(int,input().split())
print(a+b)'
WA_CODE='a,b=map(int,input().split())
print(a-b)'

echo "== Phase 5 gate: contest + leaderboard =="

for img in judge-cpp17 judge-java17 judge-python3; do
  docker image inspect "$img:latest" > /dev/null 2>&1 || { echo "missing $img — run scripts/build-judge-images.sh"; exit 1; }
done
check "contest-service healthy" UP "$(health 8085)"
check "leaderboard-service healthy" UP "$(health 8086)"

ADMIN_EMAIL="g5admin-$STAMP@example.com"
register_login "$ADMIN_EMAIL" "g5admin$STAMP" > /dev/null
docker exec "$POSTGRES" psql -U judge -d users_db -q -c "UPDATE users SET role='ADMIN' WHERE email='$ADMIN_EMAIL'" > /dev/null
ADMIN_TOKEN=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"password123\"}" > /dev/null; jget data.accessToken)
AUTH_HDR="Authorization: Bearer $ADMIN_TOKEN"

TOKEN_A=$(register_login "g5a-$STAMP@example.com" "g5a$STAMP")
TOKEN_B=$(register_login "g5b-$STAMP@example.com" "g5b$STAMP")
TOKEN_C=$(register_login "g5c-$STAMP@example.com" "g5c$STAMP")
TOKEN_F=$(register_login "g5f-$STAMP@example.com" "g5f$STAMP")
USER_A=$(uid "g5a-$STAMP@example.com")
USER_B=$(uid "g5b-$STAMP@example.com")
USER_C=$(uid "g5c-$STAMP@example.com")
USER_F=$(uid "g5f-$STAMP@example.com")

mk_problem p1; P1=$PROBLEM_ID
mk_problem p2; P2=$PROBLEM_ID

echo "-- contest lifecycle --"
START_ISO=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)-timedelta(minutes=10)).isoformat())')
END_ISO=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)+timedelta(minutes=50)).isoformat())')
CODE=$(post "$CON_SVC/api/contests" "{\"name\":\"Gate ICPC $STAMP\",\"startTime\":\"$START_ISO\",\"endTime\":\"$END_ISO\",\"freezeMinutes\":0,\"problemIds\":[\"$P1\",\"$P2\"]}" -H "$AUTH_HDR")
check "create contest (ADMIN)" 201 "$CODE"
C1=$(jget data.id)
check "contest derived status RUNNING" RUNNING "$(jget data.status)"
CODE=$(post "$CON_SVC/api/contests" "{\"name\":\"nope\",\"startTime\":\"$START_ISO\",\"endTime\":\"$END_ISO\",\"problemIds\":[\"$P1\"]}" -H "Authorization: Bearer $TOKEN_A")
check "non-admin create rejected" 403 "$CODE"
get "$CON_SVC/api/contests/$C1" > /dev/null
check "problem labels assigned" A "$(jget data.problems.0.label)"
check "second label" B "$(jget data.problems.1.label)"

check "register A" 200 "$(post "$CON_SVC/api/contests/$C1/register" '{}' -H "Authorization: Bearer $TOKEN_A")"
check "register B" 200 "$(post "$CON_SVC/api/contests/$C1/register" '{}' -H "Authorization: Bearer $TOKEN_B")"
check "re-register A idempotent" 200 "$(post "$CON_SVC/api/contests/$C1/register" '{}' -H "Authorization: Bearer $TOKEN_A")"
check "registration rows deduped" 2 "$(csql "SELECT count(*) FROM contest_registrations WHERE contest_id='$C1'")"

get "$CON_SVC/internal/contests/$C1/window?userId=$USER_A" -H "$SECRET_HDR" > /dev/null
check "window: running+registered allowed" true "$(jget data.allowed)"
get "$CON_SVC/internal/contests/$C1/window?userId=$USER_C" -H "$SECRET_HDR" > /dev/null
check "window: unregistered denied" false "$(jget data.allowed)"
submit_as "$TOKEN_C" "$P1" "$AC_CODE" "$C1"
check "unregistered contest submit rejected" 403 "$CODE"

echo "-- ICPC scoring vs hand-computed fixture (real worker) --"
submit_as "$TOKEN_A" "$P1" "$WA_CODE" "$C1"; A_WA=$SUB_ID
check "A wrong attempt accepted" 202 "$CODE"
check "A WA verdict" WA "$(wait_final "$A_WA" "$TOKEN_A")"
sleep 6
submit_as "$TOKEN_A" "$P1" "$AC_CODE" "$C1"; A_AC1=$SUB_ID
check "A first AC verdict" AC "$(wait_final "$A_AC1" "$TOKEN_A")"
sleep 6
submit_as "$TOKEN_A" "$P2" "$AC_CODE" "$C1"; A_AC2=$SUB_ID
check "A second AC verdict" AC "$(wait_final "$A_AC2" "$TOKEN_A")"
submit_as "$TOKEN_B" "$P1" "$AC_CODE" "$C1"; B_AC1=$SUB_ID
check "B AC verdict" AC "$(wait_final "$B_AC1" "$TOKEN_B")"

MA1=$(minute_of "$A_AC1"); MA2=$(minute_of "$A_AC2"); MB1=$(minute_of "$B_AC1")
EXP_A=$((MA1 + 20 + MA2))
EXP_B=$MB1
echo "   hand fixture: A solved=2 penalty=${MA1}+20+${MA2}=$EXP_A ; B solved=1 penalty=$EXP_B"

wait_live_solved "$C1" 2
get "$LB_SVC/api/contests/$C1/standings/live" > /dev/null
check "rank 1 is A" "$USER_A" "$(jget data.rows.0.userId)"
check "A solved" 2 "$(jget data.rows.0.solved)"
check "A penalty matches fixture" "$EXP_A" "$(jget data.rows.0.penaltyMinutes)"
check "rank 2 is B" "$USER_B" "$(jget data.rows.1.userId)"
check "B solved" 1 "$(jget data.rows.1.solved)"
check "B penalty matches fixture" "$EXP_B" "$(jget data.rows.1.penaltyMinutes)"
check "not frozen" false "$(jget data.frozen)"
check "mirror matches (postgres)" "2:$EXP_A" "$(lsql "SELECT solved || ':' || penalty_minutes FROM standings WHERE contest_id='$C1' AND user_id='$USER_A'")"
check "ZSET score = solved*1e9-penalty" "$(python3 -c "print(2*10**9-$EXP_A)")" "$(rcli ZSCORE "lb:$C1" "$USER_A")"
check "exactly-once ledger rows this run" 4 "$(lsql "SELECT count(*) FROM processed_events WHERE processed_at >= to_timestamp($STAMP)")"
check "A wrong attempts counted once" 1 "$(lsql "SELECT per_problem->'$P1'->>'attempts' FROM standings WHERE contest_id='$C1' AND user_id='$USER_A'")"

get "$CON_SVC/api/contests/$C1/standings" > /dev/null
check "contest-service standings proxy" "$USER_A" "$(jget data.rows.0.userId)"
check "proxy total" 2 "$(jget data.total)"

echo "-- coalesced SSE publish --"
SSE_FILE=/tmp/p5sse-$STAMP
timeout 15 docker exec "$REDIS" redis-cli SUBSCRIBE "sse:contest:$C1" > "$SSE_FILE" 2>&1 &
SSE_PID=$!
sleep 1
sleep 6
submit_as "$TOKEN_B" "$P2" "$AC_CODE" "$C1"; B_AC2=$SUB_ID
check "B second AC verdict" AC "$(wait_final "$B_AC2" "$TOKEN_B")"
wait "$SSE_PID" 2>/dev/null
grep -q '"version"' "$SSE_FILE"
check "sse:contest publish observed" 0 "$?"
wait_live_solved "$C1" 2
get "$LB_SVC/api/contests/$C1/standings/live" > /dev/null
check "B now solved 2" 2 "$(jget data.rows.1.solved)"

echo "-- rebuild after ZSET loss --"
get "$LB_SVC/api/contests/$C1/standings/live" > /dev/null
BEFORE=$(rows_json)
check "wipe ZSET" 1 "$(rcli DEL "lb:$C1")"
CODE=$(post "$LB_SVC/internal/leaderboard/$C1/rebuild" '{}' -H "$AUTH_HDR" -H "$SECRET_HDR")
check "rebuild (ADMIN+secret)" 200 "$CODE"
check "rebuilt rows" 2 "$(jget data.rebuiltRows)"
get "$LB_SVC/api/contests/$C1/standings/live" > /dev/null
check "snapshot identical after rebuild" "$BEFORE" "$(rows_json)"
check "rebuild without secret rejected" 403 "$(post "$LB_SVC/internal/leaderboard/$C1/rebuild" '{}' -H "$AUTH_HDR")"
check "rebuild as USER rejected" 403 "$(post "$LB_SVC/internal/leaderboard/$C1/rebuild" '{}' -H "Authorization: Bearer $TOKEN_A" -H "$SECRET_HDR")"

echo "-- freeze semantics --"
FSTART=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)-timedelta(minutes=10)).isoformat())')
FEND=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)+timedelta(minutes=50)).isoformat())')
CODE=$(post "$CON_SVC/api/contests" "{\"name\":\"Gate Frozen $STAMP\",\"startTime\":\"$FSTART\",\"endTime\":\"$FEND\",\"freezeMinutes\":60,\"problemIds\":[\"$P1\"]}" -H "$AUTH_HDR")
check "create frozen contest" 201 "$CODE"
C2=$(jget data.id)
post "$CON_SVC/api/contests/$C2/register" '{}' -H "Authorization: Bearer $TOKEN_F" > /dev/null
submit_as "$TOKEN_F" "$P1" "$AC_CODE" "$C2"; F_AC=$SUB_ID
check "frozen-contest AC verdict" AC "$(wait_final "$F_AC" "$TOKEN_F")"
for i in $(seq 1 30); do
  M=$(lsql "SELECT solved FROM standings WHERE contest_id='$C2' AND user_id='$USER_F'")
  [ "$M" = "1" ] && break
  sleep 1
done
check "mirror updated during freeze" 1 "$M"
get "$LB_SVC/api/contests/$C2/standings/live" > /dev/null
check "live frozen flag" true "$(jget data.frozen)"
check "ZSET untouched during freeze" 0 "$(rcli EXISTS "lb:$C2")"
check "dirty flag set for unfreeze replay" 1 "$(rcli GET "lb:dirty:$C2")"

echo "-- fail-closed window check --"
$COMPOSE stop contest-service > /dev/null 2>&1
submit_as "$TOKEN_A" "$P1" "$AC_CODE" "$C1"
check "contest submit fails closed (503)" 503 "$CODE"
$COMPOSE start contest-service > /dev/null 2>&1
for i in $(seq 1 30); do [ "$(health 8085)" = UP ] && break; sleep 2; done
check "contest-service restored" UP "$(health 8085)"

PSTART=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)-timedelta(hours=2)).isoformat())')
PEND=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)-timedelta(hours=1)).isoformat())')
post "$CON_SVC/api/contests" "{\"name\":\"Gate Past $STAMP\",\"startTime\":\"$PSTART\",\"endTime\":\"$PEND\",\"problemIds\":[\"$P1\"]}" -H "$AUTH_HDR" > /dev/null
C3=$(jget data.id)
check "register after finish rejected" 409 "$(post "$CON_SVC/api/contests/$C3/register" '{}' -H "Authorization: Bearer $TOKEN_A")"

HEALTHY=0
for p in 8081 8082 8083 8084 8085 8086; do
  [ "$(health "$p")" = UP ] && HEALTHY=$((HEALTHY + 1))
done
check "full stack healthy at end" 6 "$HEALTHY"
LEFTOVER=$(docker ps --format '{{.Names}}' | grep '^judge-' | grep -v 'judge-worker' | wc -l)
check "no sandbox containers left behind" 0 "$LEFTOVER"

echo
echo "== RESULT: $PASS passed, $FAIL failed =="
[ "$FAIL" -eq 0 ]