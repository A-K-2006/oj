#!/usr/bin/env bash
# Phase 1 exit gate: register -> verify -> login -> refresh -> rotate -> reuse-revoke
# -> logout -> stream-token TTL -> password reset, against live services + real Postgres/Redis.
set -u

USER_SVC=http://localhost:8081
AUTH_SVC=http://localhost:8082
BODY=/tmp/p1body
PASS=0
FAIL=0

jget() {
  python3 - "$1" <<'EOF'
import json, sys
d = json.load(open('/tmp/p1body'))
for k in sys.argv[1].split('.'):
    d = d[k]
print(str(d).lower() if isinstance(d, bool) else d)
EOF
}

check() {
  local desc="$1" expected="$2" actual="$3"
  if [ "$expected" = "$actual" ]; then
    PASS=$((PASS + 1)); printf 'PASS  %-55s (HTTP %s)\n' "$desc" "$actual"
  else
    FAIL=$((FAIL + 1)); printf 'FAIL  %-55s expected %s, got %s\n' "$desc" "$expected" "$actual"
    cat "$BODY" 2>/dev/null; echo
  fi
}

post() { # url json [extra curl args...]
  local url="$1" data="$2"; shift 2
  curl -s -o "$BODY" -w '%{http_code}' -X POST "$url" -H 'Content-Type: application/json' -d "$data" "$@"
}

get() { # url [extra curl args...]
  local url="$1"; shift
  curl -s -o "$BODY" -w '%{http_code}' "$url" "$@"
}

STAMP=$(date +%s)
EMAIL="gate-${STAMP}@example.com"
USERNAME="gate${STAMP}"

echo "== Phase 1 gate: user-service + auth-service =="

CODE=$(post "$USER_SVC/api/users/register" "{\"email\":\"$EMAIL\",\"username\":\"$USERNAME\",\"password\":\"password123\"}")
check "register" 201 "$CODE"
USER_ID=$(jget data.id)

CODE=$(post "$USER_SVC/api/users/register" "{\"email\":\"$EMAIL\",\"username\":\"other${STAMP}\",\"password\":\"password123\"}")
check "duplicate email rejected" 409 "$CODE"

CODE=$(get "$USER_SVC/api/dev/tokens?email=$EMAIL&purpose=EMAIL_VERIFY")
check "dev mailbox has verification token" 200 "$CODE"
VTOKEN=$(jget data.token)

CODE=$(post "$USER_SVC/api/users/verify-email" "{\"token\":\"$VTOKEN\"}")
check "verify email" 200 "$CODE"

CODE=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$EMAIL\",\"password\":\"password123\"}")
check "login" 200 "$CODE"
ACCESS=$(jget data.accessToken)
REFRESH=$(jget data.refreshToken)

CODE=$(get "$USER_SVC/api/users/me" -H "Authorization: Bearer $ACCESS")
check "GET /users/me with access JWT" 200 "$CODE"
VERIFIED=$(jget data.emailVerified)
check "emailVerified is true" true "$VERIFIED"

CODE=$(post "$AUTH_SVC/api/auth/refresh" "{\"refreshToken\":\"$REFRESH\"}")
check "refresh rotates token" 200 "$CODE"
REFRESH2=$(jget data.refreshToken)
if [ "$REFRESH" != "$REFRESH2" ]; then
  PASS=$((PASS + 1)); echo "PASS  rotated refresh token differs"
else
  FAIL=$((FAIL + 1)); echo "FAIL  rotated refresh token did not change"
fi

CODE=$(post "$AUTH_SVC/api/auth/refresh" "{\"refreshToken\":\"$REFRESH\"}")
check "reuse of old refresh token rejected" 401 "$CODE"

CODE=$(post "$AUTH_SVC/api/auth/refresh" "{\"refreshToken\":\"$REFRESH2\"}")
check "whole family revoked after reuse" 401 "$CODE"

CODE=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$EMAIL\",\"password\":\"password123\"}")
check "login again (fresh family)" 200 "$CODE"
REFRESH3=$(jget data.refreshToken)

CODE=$(post "$AUTH_SVC/api/auth/logout" "{\"refreshToken\":\"$REFRESH3\"}")
check "logout" 200 "$CODE"

CODE=$(post "$AUTH_SVC/api/auth/refresh" "{\"refreshToken\":\"$REFRESH3\"}")
check "refresh after logout rejected" 401 "$CODE"

CODE=$(post "$AUTH_SVC/api/auth/stream-token" '{}' -H "Authorization: Bearer $ACCESS")
check "stream token issued" 200 "$CODE"
STREAM_TOKEN=$(jget data.streamToken)
KEY_HASH=$(python3 -c "import hashlib,sys;print(hashlib.sha256(sys.argv[1].encode()).hexdigest())" "$STREAM_TOKEN")
REDIS_CONTAINER=$(docker ps -qf ancestor=redis:7-alpine | head -1)
TTL=$(docker exec "$REDIS_CONTAINER" redis-cli TTL "sse:token:$KEY_HASH")
VALUE=$(docker exec "$REDIS_CONTAINER" redis-cli GET "sse:token:$KEY_HASH")
if [ "$TTL" -ge 1 ] && [ "$TTL" -le 30 ] && [ "$VALUE" = "$USER_ID" ]; then
  PASS=$((PASS + 1)); echo "PASS  stream token in Redis (TTL=${TTL}s, bound to userId)"
else
  FAIL=$((FAIL + 1)); echo "FAIL  stream token Redis entry: TTL=$TTL value=$VALUE userId=$USER_ID"
fi

CODE=$(post "$USER_SVC/api/users/password-reset/request" "{\"email\":\"$EMAIL\"}")
check "password reset requested" 202 "$CODE"
CODE=$(get "$USER_SVC/api/dev/tokens?email=$EMAIL&purpose=PASSWORD_RESET")
check "dev mailbox has reset token" 200 "$CODE"
RTOKEN=$(jget data.token)
CODE=$(post "$USER_SVC/api/users/password-reset/confirm" "{\"token\":\"$RTOKEN\",\"newPassword\":\"new-password-456\"}")
check "password reset confirmed" 200 "$CODE"

CODE=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$EMAIL\",\"password\":\"password123\"}")
check "old password no longer works" 401 "$CODE"
CODE=$(post "$AUTH_SVC/api/auth/login" "{\"email\":\"$EMAIL\",\"password\":\"new-password-456\"}")
check "new password works" 200 "$CODE"

CODE=$(post "$USER_SVC/internal/users/authenticate" "{\"email\":\"$EMAIL\",\"password\":\"new-password-456\"}")
check "internal endpoint without secret rejected" 403 "$CODE"

echo
echo "== RESULT: $PASS passed, $FAIL failed =="
[ "$FAIL" -eq 0 ]
