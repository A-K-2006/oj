#!/usr/bin/env bash
# Phase 4 exit gate: every verdict produced correctly end-to-end (submit -> outbox ->
# worker -> sandbox -> verdict -> submission), abuse suite contained with the stack
# still healthy, and a 2-worker scale-out round.
set -u

USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
PROB_SVC=http://localhost:8083
SUB_SVC=http://localhost:8084
BODY=/tmp/p4body
PASS=0
FAIL=0
STAMP=$(date +%s)
POSTGRES=$(docker ps -qf name=postgres | head -1)
COMPOSE="docker compose -f $(dirname "$0")/../docker/docker-compose.yml"

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/p4body'))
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
sql() { docker exec "$POSTGRES" psql -U judge -d submissions_db -tAc "$1"; }

register_login() {
  post "$USER_SVC/api/users/register" "{\"email\":\"$1\",\"username\":\"$2\",\"password\":\"password123\"}" > /dev/null
  post "$AUTH_SVC/api/auth/login" "{\"email\":\"$1\",\"password\":\"password123\"}" > /dev/null
  jget data.accessToken
}

# submit_code <tag> <language> <code> -> sets SUB_ID / SUB_TOKEN
submit_code() {
  SUB_TOKEN=$(register_login "g4-$1-$STAMP@example.com" "g4$1$STAMP")
  local payload
  payload=$(python3 -c 'import json,sys; print(json.dumps({"problemId": sys.argv[1], "language": sys.argv[2], "code": sys.argv[3]}))' "$PROBLEM_ID" "$2" "$3")
  CODE=$(post "$SUB_SVC/api/submissions" "$payload" -H "Authorization: Bearer $SUB_TOKEN" -H "Idempotency-Key: g4-$1-$STAMP")
  SUB_ID=$(jget data.id)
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

verdict_case() { # <tag> <language> <code> <expected>
  submit_code "$1" "$2" "$3"
  check "submit $1 accepted" 202 "$CODE"
  check "$1 verdict" "$4" "$(wait_final "$SUB_ID" "$SUB_TOKEN")"
}

echo "== Phase 4 gate: judge-worker + sandbox =="

for img in judge-cpp17 judge-java17 judge-python3; do
  docker image inspect "$img:latest" > /dev/null 2>&1 || { echo "missing $img — run scripts/build-judge-images.sh"; exit 1; }
done

ADMIN_EMAIL="g4admin-$STAMP@example.com"
register_login "$ADMIN_EMAIL" "g4admin$STAMP" > /dev/null
docker exec "$POSTGRES" psql -U judge -d users_db -q -c "UPDATE users SET role='ADMIN' WHERE email='$ADMIN_EMAIL'" > /dev/null
ADMIN_TOKEN=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"password123\"}" > /dev/null; jget data.accessToken)
AUTH_HDR="Authorization: Bearer $ADMIN_TOKEN"

CODE=$(post "$PROB_SVC/api/problems" "{\"slug\":\"g4-$STAMP\",\"title\":\"Gate Sum\",\"statementMd\":\"# Add\",\"difficulty\":\"EASY\",\"timeLimitMs\":1000,\"memoryLimitKb\":65536}" -H "$AUTH_HDR")
check "create problem (ADMIN)" 201 "$CODE"
PROBLEM_ID=$(jget data.id)
python3 - "$STAMP" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(f'/tmp/p4-{sys.argv[1]}.zip', 'w') as z:
    z.writestr('1.in', '1 2\n'); z.writestr('1.out', '3\n')
EOF
CODE=$(curl -s -o "$BODY" -w '%{http_code}' -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_HDR" -F "file=@/tmp/p4-$STAMP.zip" -F "sampleCount=1")
check "upload test set" 201 "$CODE"

echo "-- verdict matrix --"
verdict_case ac PYTHON3 'a,b=map(int,input().split())
print(a+b)' AC
AC_SUB_ID=$SUB_ID
verdict_case wa PYTHON3 'a,b=map(int,input().split())
print(a-b)' WA
verdict_case tle PYTHON3 'while True:
    pass' TLE
verdict_case mle PYTHON3 'x = bytearray(256*1024*1024)
print(len(x))' MLE
verdict_case re PYTHON3 'import sys
sys.exit(3)' RE
verdict_case ce PYTHON3 'def broken(' CE
verdict_case pe PYTHON3 'import sys
while True:
    sys.stdout.write("x"*65536)' PE
verdict_case cpp CPP17 '#include <iostream>
int main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<std::endl;}' AC
verdict_case java JAVA17 'public class Main{public static void main(String[] a){java.util.Scanner s=new java.util.Scanner(System.in);System.out.println(s.nextInt()+s.nextInt());}}' AC

EVENTS=$(sql "SELECT string_agg(status, ',' ORDER BY seq) FROM submission_events WHERE submission_id='$AC_SUB_ID'")
check "AC event log PENDING,RUNNING,AC" "PENDING,RUNNING,AC" "$EVENTS"

echo "-- abuse suite --"
submit_code fork PYTHON3 'import os
while True:
    os.fork()'
FORK_STATUS=$(wait_final "$SUB_ID" "$SUB_TOKEN")
case "$FORK_STATUS" in RE|TLE) FORK=contained;; *) FORK="$FORK_STATUS";; esac
check "fork bomb contained (pids-limit)" contained "$FORK"

HEALTHY=0
for p in 8081 8082 8083 8084; do
  s=$(curl -s -m 2 "http://localhost:$p/actuator/health" | python3 -c 'import json,sys; print(json.load(sys.stdin)["status"])' 2>/dev/null)
  [ "$s" = UP ] && HEALTHY=$((HEALTHY + 1))
done
check "stack healthy after fork bomb" 4 "$HEALTHY"

verdict_case net PYTHON3 'import urllib.request
urllib.request.urlopen("http://example.com", timeout=2)' RE
verdict_case sock PYTHON3 'print(open("/var/run/docker.sock").read())' RE

LEFTOVER=$(docker ps --format '{{.Names}}' | grep '^judge-' | grep -v 'judge-worker' | wc -l)
check "no sandbox containers left behind" 0 "$LEFTOVER"

echo "-- scale-out: 2 workers --"
$COMPOSE up -d --scale judge-worker=2 judge-worker > /dev/null 2>&1
for i in $(seq 1 45); do
  N=$(docker ps -qf name=judge-worker | wc -l)
  H=$(docker ps --filter name=judge-worker --format '{{.Status}}' | grep -c healthy)
  [ "$N" -eq 2 ] && [ "$H" -eq 2 ] && break
  sleep 2
done
check "two workers running+healthy" 2 "$H"
verdict_case scaled PYTHON3 'a,b=map(int,input().split())
print(a+b)' AC
$COMPOSE up -d --scale judge-worker=1 judge-worker > /dev/null 2>&1
sleep 3
N=$(docker ps -qf name=judge-worker | wc -l)
check "scaled back to one worker" 1 "$N"

echo
echo "== RESULT: $PASS passed, $FAIL failed =="
[ "$FAIL" -eq 0 ]
