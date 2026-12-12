#!/usr/bin/env bash
# Phase 2 exit gate: zip upload -> versioned test sets -> samples -> checksums verified
# against bytes read directly from MinIO (mc), plus RBAC and filters.
set -u

USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
PROB_SVC=http://localhost:8083
BODY=/tmp/p2body
PASS=0
FAIL=0
STAMP=$(date +%s)
EMAIL="gate2-${STAMP}@example.com"
SLUG="gate2-${STAMP}"
NETWORK=$(docker inspect docker-minio-1 --format '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}')
POSTGRES=$(docker ps -qf name=postgres | head -1)

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/p2body'))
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

echo "== Phase 2 gate: problem-service + MinIO test sets =="

CODE=$(post "$USER_SVC/api/users/register" "{\"email\":\"$EMAIL\",\"username\":\"gate2${STAMP}\",\"password\":\"password123\"}")
check "register admin-to-be" 201 "$CODE"
docker exec "$POSTGRES" psql -U judge -d users_db -q -c "UPDATE users SET role='ADMIN' WHERE email='$EMAIL'" > /dev/null
CODE=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$EMAIL\",\"password\":\"password123\"}")
check "login as ADMIN (dev bootstrap via SQL)" 200 "$CODE"
ADMIN_TOKEN=$(jget data.accessToken)
AUTH_HDR="Authorization: Bearer $ADMIN_TOKEN"

CODE=$(post "$PROB_SVC/api/problems" "{\"slug\":\"$SLUG\",\"title\":\"Gate Sum\",\"statementMd\":\"# Add\",\"difficulty\":\"EASY\",\"tags\":[\"gate2\"],\"timeLimitMs\":1000,\"memoryLimitKb\":65536}" -H "$AUTH_HDR")
check "create problem (ADMIN)" 201 "$CODE"
PROBLEM_ID=$(jget data.id)

python3 - "$STAMP" <<'EOF'
import sys, zipfile
stamp = sys.argv[1]
with zipfile.ZipFile(f'/tmp/p2-v1-{stamp}.zip', 'w') as z:
    z.writestr('1.in', '1 2\n'); z.writestr('1.out', '3\n')
    z.writestr('2.in', '5 7\n'); z.writestr('2.out', '12\n')
with zipfile.ZipFile(f'/tmp/p2-v2-{stamp}.zip', 'w') as z:
    z.writestr('1.in', '9 9\n'); z.writestr('1.out', '18\n')
    z.writestr('2.in', '1 1\n'); z.writestr('2.out', '2\n')
    z.writestr('3.in', '0 0\n'); z.writestr('3.out', '0\n')
with zipfile.ZipFile(f'/tmp/p2-bad-{stamp}.zip', 'w') as z:
    z.writestr('1.in', 'no pair')
EOF

CODE=$(curl -s -o "$BODY" -w '%{http_code}' -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_HDR" -F "file=@/tmp/p2-v1-$STAMP.zip" -F "sampleCount=1")
check "upload test set v1" 201 "$CODE"
check "v1 version" 1 "$(jget data.version)"
check "v1 numTests" 2 "$(jget data.numTests)"
SET1_ID=$(jget data.id)

CODE=$(get "$PROB_SVC/api/problems/$SLUG")
check "fetch problem detail" 200 "$CODE"
# command substitution strips trailing newlines on both sides
check "sample input served from MinIO" "1 2" "$(jget data.samples.0.input)"
check "sample output served from MinIO" "3" "$(jget data.samples.0.output)"
check "active test set version" 1 "$(jget data.testSetVersion)"

CODE=$(curl -s -o "$BODY" -w '%{http_code}' -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_HDR" -F "file=@/tmp/p2-v2-$STAMP.zip" -F "sampleCount=2")
check "upload test set v2" 201 "$CODE"
check "v2 version" 2 "$(jget data.version)"
SET2_ID=$(jget data.id)

CODE=$(get "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_HDR")
check "version history" 200 "$CODE"
check "v2 active" true "$(jget data.0.active)"
check "v1 deactivated" false "$(jget data.1.active)"

CODE=$(get "$PROB_SVC/internal/problems/$PROBLEM_ID" -H "X-Internal-Secret: dev-internal-secret")
check "internal problem metadata" 200 "$CODE"
check "internal activeTestSetId points at v2" "$SET2_ID" "$(jget data.activeTestSetId)"

CODE=$(get "$PROB_SVC/internal/test-sets/$SET2_ID" -H "X-Internal-Secret: dev-internal-secret")
check "internal test-set metadata" 200 "$CODE"
IN_KEY=$(jget data.tests.0.inputKey)
OUT_KEY=$(jget data.tests.0.outputKey)
IN_SHA=$(jget data.tests.0.inputSha256)
OUT_SHA=$(jget data.tests.0.outputSha256)

# minio/mc is gone from Docker Hub; the bitnami MinIO image bundles mc on PATH.
# MC_CONFIG_DIR: image runs as uid 1001 with HOME=/ (unwritable for mc's config).
MC="docker run --rm --network $NETWORK -e MC_CONFIG_DIR=/tmp/mc --entrypoint sh bitnamilegacy/minio:2025.7.23-debian-12-r5 -c"
ACTUAL_IN=$($MC "mc alias set local http://minio:9000 judgeadmin judgeadmin >/dev/null 2>&1 && mc cat local/judge-tests/$IN_KEY" | sha256sum | cut -d' ' -f1)
ACTUAL_OUT=$($MC "mc alias set local http://minio:9000 judgeadmin judgeadmin >/dev/null 2>&1 && mc cat local/judge-tests/$OUT_KEY" | sha256sum | cut -d' ' -f1)
check "MinIO input bytes match metadata sha256" "$IN_SHA" "$ACTUAL_IN"
check "MinIO output bytes match metadata sha256" "$OUT_SHA" "$ACTUAL_OUT"

CODE=$(post "$USER_SVC/api/users/register" "{\"email\":\"plain-${STAMP}@example.com\",\"username\":\"plain${STAMP}\",\"password\":\"password123\"}")
check "register plain user" 201 "$CODE"
CODE=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"plain-${STAMP}@example.com\",\"password\":\"password123\"}")
USER_TOKEN=$(jget data.accessToken)
CODE=$(curl -s -o "$BODY" -w '%{http_code}' -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "Authorization: Bearer $USER_TOKEN" -F "file=@/tmp/p2-v1-$STAMP.zip")
check "USER cannot upload test sets" 403 "$CODE"

CODE=$(curl -s -o "$BODY" -w '%{http_code}' -X POST "$PROB_SVC/api/problems/$PROBLEM_ID/test-sets" -H "$AUTH_HDR" -F "file=@/tmp/p2-bad-$STAMP.zip")
check "invalid zip rejected" 400 "$CODE"

CODE=$(get "$PROB_SVC/api/problems?difficulty=EASY&tag=gate2&size=100")
check "list filter by tag+difficulty" 200 "$CODE"
FOUND=$(python3 -c "import json;d=json.load(open('/tmp/p2body'));print(any(p['slug']=='$SLUG' for p in d['data']['content']))")
check "filtered list contains problem" True "$FOUND"

echo
echo "== RESULT: $PASS passed, $FAIL failed =="
[ "$FAIL" -eq 0 ]
