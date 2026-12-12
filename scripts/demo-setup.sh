#!/usr/bin/env bash
# Demo fixture for the browser UI: admin + problems with test sets + running contests.
# Idempotent-ish: reuses the admin/problems if present, always creates fresh contests.
set -euo pipefail
USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
PROB_SVC=http://localhost:8083
CONTEST_SVC=http://localhost:8085
BODY=/tmp/demobody

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/demobody'))
for k in sys.argv[1].split('.'):
    d = d[int(k)] if isinstance(d, list) else d[k]
print(str(d).lower() if isinstance(d, bool) else d)
EOF
}

ADMIN_EMAIL=demo-admin@judge.local
curl -s -o "$BODY" -X POST "$USER_SVC/api/users/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$ADMIN_EMAIL\",\"username\":\"demoadmin\",\"password\":\"password123\"}" > /dev/null || true
POSTGRES=$(docker ps -qf name=postgres | head -1)
docker exec "$POSTGRES" psql -U judge -d users_db -q -c "UPDATE users SET role='ADMIN' WHERE email='$ADMIN_EMAIL'" > /dev/null
curl -s -o "$BODY" -X POST "$AUTH_SVC/api/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$ADMIN_EMAIL\",\"password\":\"password123\"}" > /dev/null
ADMIN_TOKEN=$(jget data.accessToken)
AUTH="Authorization: Bearer $ADMIN_TOKEN"

ensure_problem() { # slug title statement zip difficulty tagsjson
  local slug=$1 title=$2 stmt=$3 zip=$4 diff=${5:-EASY} tags=${6:-[]}
  curl -s -o "$BODY" -X POST "$PROB_SVC/api/problems" -H "$AUTH" -H 'Content-Type: application/json' \
    -d "{\"slug\":\"$slug\",\"title\":\"$title\",\"statementMd\":\"$stmt\",\"difficulty\":\"$diff\",\"timeLimitMs\":1000,\"memoryLimitKb\":65536,\"tags\":$tags}" > /dev/null
  local pid
  pid=$(jget data.id 2>/dev/null || true)
  if [ -z "$pid" ]; then
    curl -s -o "$BODY" "$PROB_SVC/api/problems/$slug" -H "$AUTH" > /dev/null
    pid=$(jget data.id)
  else
    curl -s -o "$BODY" -X POST "$PROB_SVC/api/problems/$pid/test-sets" -H "$AUTH" \
      -F "file=@$zip" -F "sampleCount=2" > /dev/null
  fi
  echo "$pid"
}

python3 - <<'EOF'
import zipfile
with zipfile.ZipFile('/tmp/demo-sum.zip', 'w') as z:
    z.writestr('1.in', '1 2\n');  z.writestr('1.out', '3\n')
    z.writestr('2.in', '5 7\n');  z.writestr('2.out', '12\n')
    z.writestr('3.in', '-3 4\n'); z.writestr('3.out', '1\n')
with zipfile.ZipFile('/tmp/demo-triple.zip', 'w') as z:
    z.writestr('1.in', '1 2 3\n');    z.writestr('1.out', '6\n')
    z.writestr('2.in', '10 20 30\n'); z.writestr('2.out', '60\n')
    z.writestr('3.in', '0 0 0\n');    z.writestr('3.out', '0\n')
with zipfile.ZipFile('/tmp/demo-reverse.zip', 'w') as z:
    z.writestr('1.in', 'hello world\n');     z.writestr('1.out', 'world hello\n')
    z.writestr('2.in', 'a b c\n');           z.writestr('2.out', 'c b a\n')
    z.writestr('3.in', 'judge\n');           z.writestr('3.out', 'judge\n')
with zipfile.ZipFile('/tmp/demo-gcd.zip', 'w') as z:
    z.writestr('1.in', '12 18\n');   z.writestr('1.out', '6\n')
    z.writestr('2.in', '7 13\n');    z.writestr('2.out', '1\n')
    z.writestr('3.in', '100 10\n');  z.writestr('3.out', '10\n')
EOF

SUM_ID=$(ensure_problem demo-sum "Sum of Two" "# Sum of Two\nRead two integers, print their sum." /tmp/demo-sum.zip)
TRIPLE_ID=$(ensure_problem demo-triple "Triple Sum" "# Triple Sum\nRead three integers, print their sum." /tmp/demo-triple.zip)
REVERSE_ID=$(ensure_problem demo-reverse "Reverse Words" "# Reverse Words\nRead a line of words, print them in reverse order." /tmp/demo-reverse.zip MEDIUM '["strings","implementation"]')
GCD_ID=$(ensure_problem demo-gcd-hard "GCD of Many" "# GCD of Many\nRead integers on one line, print their greatest common divisor." /tmp/demo-gcd.zip HARD '["math","number-theory"]')

make_contest() { # name start end freeze
  curl -s -o "$BODY" -X POST "$CONTEST_SVC/api/contests" -H "$AUTH" -H 'Content-Type: application/json' \
    -d "{\"name\":\"$1\",\"startTime\":\"$2\",\"endTime\":\"$3\",\"freezeMinutes\":$4,\"problemIds\":[\"$SUM_ID\",\"$TRIPLE_ID\"]}" > /dev/null
  jget data.id
}

WINDOW=$(python3 -c 'from datetime import datetime,timedelta,timezone
n=datetime.now(timezone.utc)
print((n-timedelta(seconds=60)).strftime("%Y-%m-%dT%H:%M:%SZ"), (n+timedelta(hours=2)).strftime("%Y-%m-%dT%H:%M:%SZ"))')
CONTEST_ID=$(make_contest "Demo Contest" "${WINDOW% *}" "${WINDOW#* }" 0)

# freezeMinutes > duration => frozen from creation, so QA never races the freeze window
FWINDOW=$(python3 -c 'from datetime import datetime,timedelta,timezone
n=datetime.now(timezone.utc)
print((n-timedelta(seconds=60)).strftime("%Y-%m-%dT%H:%M:%SZ"), (n+timedelta(minutes=30)).strftime("%Y-%m-%dT%H:%M:%SZ"))')
FREEZE_CONTEST_ID=$(make_contest "Demo Freeze Contest" "${FWINDOW% *}" "${FWINDOW#* }" 31)

cat > /tmp/demo-env.sh <<EOF
export CONTEST_ID=$CONTEST_ID
export SUM_ID=$SUM_ID
export TRIPLE_ID=$TRIPLE_ID
export REVERSE_ID=$REVERSE_ID
export GCD_ID=$GCD_ID
export FREEZE_CONTEST_ID=$FREEZE_CONTEST_ID
export ADMIN_TOKEN=$ADMIN_TOKEN
EOF
echo "demo ready: contest=$CONTEST_ID freeze=$FREEZE_CONTEST_ID problems=sum:$SUM_ID triple:$TRIPLE_ID reverse:$REVERSE_ID gcd:$GCD_ID"
echo "UI: http://localhost:8080/  (register any user, join the contest, submit)"
