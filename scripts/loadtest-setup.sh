#!/usr/bin/env bash
# Phase 9 load-test fixture: admin + published problem + 1-test AC set.
# Writes /tmp/lt-env.sh (source it or pass PROBLEM_ID/STAMP to k6 via -e).
set -euo pipefail
USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
PROB_SVC=http://localhost:8083
STAMP=$(date +%s)
BODY=/tmp/ltbody

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/ltbody'))
for k in sys.argv[1].split('.'):
    d = d[int(k)] if isinstance(d, list) else d[k]
print(str(d).lower() if isinstance(d, bool) else d)
EOF
}

EMAIL="ltadmin-$STAMP@example.com"
curl -s -o "$BODY" -X POST "$USER_SVC/api/users/register" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"username\":\"ltadmin$STAMP\",\"password\":\"password123\"}" > /dev/null
POSTGRES=$(docker ps -qf name=postgres | head -1)
docker exec "$POSTGRES" psql -U judge -d users_db -q -c "UPDATE users SET role='ADMIN' WHERE email='$EMAIL'" > /dev/null
curl -s -o "$BODY" -X POST "$AUTH_SVC/api/auth/login" -H 'Content-Type: application/json' \
  -d "{\"email\":\"$EMAIL\",\"password\":\"password123\"}" > /dev/null
ADMIN_TOKEN=$(jget data.accessToken)

curl -s -o "$BODY" -X POST "$PROB_SVC/api/problems" -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d "{\"slug\":\"lt-$STAMP\",\"title\":\"Load Sum\",\"statementMd\":\"# Add\",\"difficulty\":\"EASY\",\"timeLimitMs\":1000,\"memoryLimitKb\":65536}" > /dev/null
PROBLEM_ID=$(jget data.id)

python3 - "$STAMP" <<'EOF'
import sys, zipfile
with zipfile.ZipFile(f'/tmp/lt-{sys.argv[1]}.zip', 'w') as z:
    z.writestr('1.in', '1 2\n'); z.writestr('1.out', '3\n')
EOF
curl -s -o "$BODY" -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "Authorization: Bearer $ADMIN_TOKEN" \
  -F "file=@/tmp/lt-$STAMP.zip" -F "sampleCount=1" > /dev/null

cat > /tmp/lt-env.sh <<EOF
export PROBLEM_ID=$PROBLEM_ID
export STAMP=$STAMP
export ADMIN_TOKEN=$ADMIN_TOKEN
EOF
echo "fixture ready: PROBLEM_ID=$PROBLEM_ID STAMP=$STAMP (env in /tmp/lt-env.sh)"
