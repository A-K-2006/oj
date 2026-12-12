#!/usr/bin/env bash
# Phase 6 exit gate: SSE resume after disconnect (Last-Event-ID replay), cross-instance
# fan-out via Redis pub/sub, heartbeat observed — plus standings stream with usernames,
# freeze marker, per-user cap eviction, emitter cleanup, and token/ownership negatives.
set -u

USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
PROB_SVC=http://localhost:8083
SUB_SVC=http://localhost:8084
CON_SVC=http://localhost:8085
NOTIF_SVC=http://localhost:8087
NOTIF_SVC2=http://localhost:8088
BODY=/tmp/p6body
PASS=0
FAIL=0
STAMP=$(date +%s)
POSTGRES=$(docker ps -qf name=postgres | head -1)
COMPOSE="docker compose -f $(dirname "$0")/../docker/docker-compose.yml"
SSE_PIDS=()

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/p6body'))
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
nsql() { docker exec "$POSTGRES" psql -U judge -d notifications_db -tAc "$1"; }
health() { curl -s -m 2 "http://localhost:$1/actuator/health" | python3 -c 'import json,sys; print(json.load(sys.stdin)["status"])' 2>/dev/null; }

register_login() {
  post "$USER_SVC/api/users/register" "{\"email\":\"$1\",\"username\":\"$2\",\"password\":\"password123\"}" > /dev/null
  post "$AUTH_SVC/api/auth/login" "{\"email\":\"$1\",\"password\":\"password123\"}" > /dev/null
  jget data.accessToken
}

stream_token() { # $1=jwt -> echoes single-use stream token
  post "$AUTH_SVC/api/auth/stream-token" '{}' -H "Authorization: Bearer $1" > /dev/null
  jget data.streamToken
}

sse_open() { # $1=outfile $2=url $3=window-secs [$4=lastEventId]
  if [ -n "${4:-}" ]; then
    timeout "$3" curl -sN "$2" -H "Last-Event-ID: $4" > "$1" 2>&1 &
  else
    timeout "$3" curl -sN "$2" > "$1" 2>&1 &
  fi
  SSE_PIDS+=($!)
}

submit_code() { # $1=token $2=code [$3=contestId] -> sets CODE / SUB_ID
  local payload
  payload=$(python3 -c 'import json,sys
d={"problemId":sys.argv[1],"language":"PYTHON3","code":sys.argv[2]}
if len(sys.argv)>3 and sys.argv[3]: d["contestId"]=sys.argv[3]
print(json.dumps(d))' "$PROBLEM_ID" "$2" "${3:-}")
  CODE=$(post "$SUB_SVC/api/submissions" "$payload" -H "Authorization: Bearer $1" -H "Idempotency-Key: g6-$STAMP-$RANDOM")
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

sse_status() { # status probe on a stream that may stay open: bounded, headers only
  curl -s -m 3 -o /dev/null -w '%{http_code}' "$1"
}

grep_check() { # $1=desc $2=file $3=pattern
  if grep -q "$3" "$2" 2>/dev/null; then
    check "$1" present present
  else
    check "$1" present absent
  fi
}

AC_CODE='a,b=map(int,input().split())
print(a+b)'
WA_CODE='a,b=map(int,input().split())
print(a-b)'

echo "== Phase 6 gate: notification-service + SSE =="

for img in judge-cpp17 judge-java17 judge-python3; do
  docker image inspect "$img:latest" > /dev/null 2>&1 || { echo "missing $img — run scripts/build-judge-images.sh"; exit 1; }
done
check "notification-service healthy" UP "$(health 8087)"

ADMIN_EMAIL="g6admin-$STAMP@example.com"
register_login "$ADMIN_EMAIL" "g6admin$STAMP" > /dev/null
docker exec "$POSTGRES" psql -U judge -d users_db -q -c "UPDATE users SET role='ADMIN' WHERE email='$ADMIN_EMAIL'" > /dev/null
ADMIN_TOKEN=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"password123\"}" > /dev/null; jget data.accessToken)
AUTH_HDR="Authorization: Bearer $ADMIN_TOKEN"

TOKEN_A=$(register_login "g6a-$STAMP@example.com" "g6a$STAMP")
TOKEN_B=$(register_login "g6b-$STAMP@example.com" "g6b$STAMP")
TOKEN_F=$(register_login "g6f-$STAMP@example.com" "g6f$STAMP")
USER_A_NAME="g6a$STAMP"

post "$PROB_SVC/api/problems" "{\"slug\":\"g6-$STAMP\",\"title\":\"Gate Sum\",\"statementMd\":\"# Add\",\"difficulty\":\"EASY\",\"timeLimitMs\":1000,\"memoryLimitKb\":65536}" -H "$AUTH_HDR" > /dev/null
PROBLEM_ID=$(jget data.id)
python3 - "$STAMP" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(f'/tmp/p6-{sys.argv[1]}.zip', 'w') as z:
    z.writestr('1.in', '1 2\n'); z.writestr('1.out', '3\n')
EOF
curl -s -o "$BODY" -w '%{http_code}' -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_HDR" -F "file=@/tmp/p6-$STAMP.zip" -F "sampleCount=1" > /dev/null

echo "-- token negatives --"
CODE=$(sse_status "$NOTIF_SVC/api/users/me/events?token=bogus")
check "invalid stream token rejected" 401 "$CODE"
TOK=$(stream_token "$TOKEN_A")
CODE=$(sse_status "$NOTIF_SVC/api/users/me/events?token=$TOK")
check "valid stream token accepted" 200 "$CODE"
CODE=$(sse_status "$NOTIF_SVC/api/users/me/events?token=$TOK")
check "stream token single-use (GETDEL)" 401 "$CODE"

echo "-- submission stream: live status + verdict + close --"
TOK=$(stream_token "$TOKEN_A")
submit_code "$TOKEN_A" "$AC_CODE"
check "submit accepted" 202 "$CODE"
SUB1=$SUB_ID
SSE1=/tmp/p6sse1-$STAMP
sse_open "$SSE1" "$NOTIF_SVC/api/submissions/$SUB1/events?token=$TOK" 30
check "AC verdict" AC "$(wait_final "$SUB1" "$TOKEN_A")"
sleep 3
grep_check "status event streamed" "$SSE1" 'event:status'
grep_check "verdict event streamed" "$SSE1" 'event:verdict'
grep_check "verdict marked final" "$SSE1" '"final":true'
grep_check "SSE id = submission seq" "$SSE1" 'id:3'
wait "${SSE_PIDS[-1]}" 2>/dev/null
check "server closed stream after final (curl exit)" 0 "$?"

echo "-- resume after disconnect: Last-Event-ID replay --"
sleep 6
submit_code "$TOKEN_A" "$WA_CODE"
SUB2=$SUB_ID
check "WA verdict" WA "$(wait_final "$SUB2" "$TOKEN_A")"
TOK=$(stream_token "$TOKEN_A")
SSE2=/tmp/p6sse2-$STAMP
sse_open "$SSE2" "$NOTIF_SVC/api/submissions/$SUB2/events?token=$TOK" 15 2
sleep 3
grep_check "missed verdict replayed" "$SSE2" 'event:verdict'
grep_check "replay keyed at id 3" "$SSE2" 'id:3'
if grep -q 'event:status' "$SSE2" 2>/dev/null; then
  check "already-seen events not replayed" absent present
else
  check "already-seen events not replayed" absent absent
fi

echo "-- ownership --"
TOK_B=$(stream_token "$TOKEN_B")
CODE=$(sse_status "$NOTIF_SVC/api/submissions/$SUB1/events?token=$TOK_B")
check "foreign submission stream rejected" 403 "$CODE"

echo "-- user stream: heartbeat + live notification --"
TOK_B=$(stream_token "$TOKEN_B")
SSE3=/tmp/p6sse3-$STAMP
sse_open "$SSE3" "$NOTIF_SVC/api/users/me/events?token=$TOK_B" 25
submit_code "$TOKEN_B" "$AC_CODE"
SUB3=$SUB_ID
check "B AC verdict" AC "$(wait_final "$SUB3" "$TOKEN_B")"
sleep 17
grep_check "heartbeat comment observed" "$SSE3" ':hb'
grep_check "notification event streamed" "$SSE3" 'event:notification'
grep_check "VERDICT_READY type" "$SSE3" '"type":"VERDICT_READY"'

echo "-- notifications REST fallback --"
CODE=$(get "$NOTIF_SVC/api/users/me/notifications?afterSeq=0&limit=50" -H "Authorization: Bearer $TOKEN_B")
check "list notifications (JWT)" 200 "$CODE"
check "B has one notification" 1 "$(jget data.total)"
NID=$(jget data.notifications.0.id)
CODE=$(post "$NOTIF_SVC/api/users/me/notifications/$NID/read" '{}' -H "Authorization: Bearer $TOKEN_B")
check "mark read" 200 "$CODE"
check "read_at persisted" 1 "$(nsql "SELECT count(*) FROM notifications WHERE id='$NID' AND read_at IS NOT NULL")"

echo "-- standings stream: snapshot + username + live update --"
START_ISO=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)-timedelta(minutes=10)).isoformat())')
END_ISO=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)+timedelta(minutes=50)).isoformat())')
post "$CON_SVC/api/contests" "{\"name\":\"Gate SSE $STAMP\",\"startTime\":\"$START_ISO\",\"endTime\":\"$END_ISO\",\"freezeMinutes\":0,\"problemIds\":[\"$PROBLEM_ID\"]}" -H "$AUTH_HDR" > /dev/null
C1=$(jget data.id)
post "$CON_SVC/api/contests/$C1/register" '{}' -H "Authorization: Bearer $TOKEN_A" > /dev/null
TOK=$(stream_token "$TOKEN_A")
SSE4=/tmp/p6sse4-$STAMP
sse_open "$SSE4" "$NOTIF_SVC/api/contests/$C1/standings/stream?token=$TOK" 40
sleep 2
grep_check "standings snapshot on connect" "$SSE4" 'event:standings'
sleep 6
submit_code "$TOKEN_A" "$AC_CODE" "$C1"
SUB4=$SUB_ID
check "contest AC verdict" AC "$(wait_final "$SUB4" "$TOKEN_A")"
sleep 5
grep_check "username enriched in standings" "$SSE4" "\"username\":\"$USER_A_NAME\""
grep_check "solved count in standings" "$SSE4" '"solved":1'

echo "-- freeze marker via heartbeat sweep --"
FEND=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)+timedelta(seconds=75)).isoformat())')
FSTART=$(python3 -c 'from datetime import datetime,timedelta,timezone; print((datetime.now(timezone.utc)-timedelta(minutes=10)).isoformat())')
post "$CON_SVC/api/contests" "{\"name\":\"Gate Freeze $STAMP\",\"startTime\":\"$FSTART\",\"endTime\":\"$FEND\",\"freezeMinutes\":1,\"problemIds\":[\"$PROBLEM_ID\"]}" -H "$AUTH_HDR" > /dev/null
C2=$(jget data.id)
TOK=$(stream_token "$TOKEN_F")
SSE5=/tmp/p6sse5-$STAMP
sse_open "$SSE5" "$NOTIF_SVC/api/contests/$C2/standings/stream?token=$TOK" 50
sleep 35
grep_check "freeze marker at boundary" "$SSE5" 'event:freeze'

echo "-- cross-instance fan-out (2 instances) --"
$COMPOSE up -d --scale notification-service=2 notification-service > /dev/null 2>&1
for i in $(seq 1 45); do
  N=$(docker ps -qf name=notification-service | wc -l)
  [ "$N" -eq 2 ] && [ "$(health 8087)" = UP ] && [ "$(health 8088)" = UP ] && break
  sleep 2
done
check "two notification instances up" 2 "$N"
TOK_B=$(stream_token "$TOKEN_B")
SSE6=/tmp/p6sse6-$STAMP
sse_open "$SSE6" "$NOTIF_SVC2/api/users/me/events?token=$TOK_B" 30
sleep 2
sleep 6
submit_code "$TOKEN_B" "$AC_CODE"
SUB5=$SUB_ID
check "B second AC verdict" AC "$(wait_final "$SUB5" "$TOKEN_B")"
sleep 4
grep_check "event consumed elsewhere arrives via Redis" "$SSE6" 'event:notification'
$COMPOSE up -d --scale notification-service=1 notification-service > /dev/null 2>&1
sleep 3
check "scaled back to one instance" 1 "$(docker ps -qf name=notification-service | wc -l)"

echo "-- per-user cap: 6th connection evicts oldest --"
CAP_FILES=()
for i in 1 2 3 4 5 6; do
  TOK=$(stream_token "$TOKEN_A")
  F=/tmp/p6cap$i-$STAMP
  CAP_FILES+=("$F")
  sse_open "$F" "$NOTIF_SVC/api/users/me/events?token=$TOK" 20
  sleep 1
done
sleep 3
grep_check "oldest connection got bye" "${CAP_FILES[0]}" 'event:bye'
grep_check "eviction reason" "${CAP_FILES[0]}" 'evicted'

echo "-- emitter cleanup --"
for pid in "${SSE_PIDS[@]}"; do wait "$pid" 2>/dev/null; done
CLEAN=0
# dead-client detection needs up to 2 heartbeat cycles (15s each) after the last close
for i in $(seq 1 60); do
  VAL=$(curl -s -m 2 "$NOTIF_SVC/actuator/metrics/sse.emitters.active" | python3 -c 'import json,sys; print(json.load(sys.stdin)["measurements"][0]["value"])' 2>/dev/null)
  [ "$VAL" = "0.0" ] || [ "$VAL" = "0" ] && { CLEAN=1; break; }
  sleep 2
done
check "active emitters gauge back to 0" 1 "$CLEAN"

HEALTHY=0
for p in 8081 8082 8083 8084 8085 8086 8087; do
  [ "$(health "$p")" = UP ] && HEALTHY=$((HEALTHY + 1))
done
check "full stack healthy at end" 7 "$HEALTHY"

echo
echo "== RESULT: $PASS passed, $FAIL failed =="
[ "$FAIL" -eq 0 ]