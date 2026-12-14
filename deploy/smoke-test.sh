#!/usr/bin/env bash
# Smoke test of a running stack through its public API (the gateway): health, public reads from two services, an admin
# sign-in and an authenticated call. Used by deploy/smoke.sh (ci.yml and build.yml) and, later, after every deploy.
#
# Usage: deploy/smoke-test.sh <api-origin> <env-file>
#   api-origin  e.g. http://localhost:8081 or https://api.example.com
#   env-file    the environment's env file; IDENTITY_BOOTSTRAP_ADMIN_EMAIL/PASSWORD are read from it
# Exit 0 when every check passes, 1 at the first failure.
set -uo pipefail

api=${1:?api origin}
api=${api%/}
env_file=${2:?env file}

value() { grep -m1 "^$1=" "$env_file" | cut -d= -f2-; }
email=$(value IDENTITY_BOOTSTRAP_ADMIN_EMAIL)
password=$(value IDENTITY_BOOTSTRAP_ADMIN_PASSWORD)

# A service is healthy before the gateway sees it in Eureka (registration and the registry refresh take up to ~60 s),
# so routed calls are retried while they answer 503.
retry() {
  local seconds=$1; shift
  local deadline=$((SECONDS + seconds))
  until "$@"; do
    if ((SECONDS >= deadline)); then return 1; fi
    sleep 8
  done
}

check() {
  local name=$1; shift
  printf '%-54s' "$name"
  if retry 120 "$@"; then
    echo "OK"
  else
    echo "FAILED"
    exit 1
  fi
}

get_ok() { curl -fsS -o /dev/null --max-time 10 "$api$1" 2>/dev/null; }
gateway_up() { curl -fsS --max-time 10 "$api/actuator/health" 2>/dev/null | grep -q '"UP"'; }

login() {
  local body
  body=$(curl -fsS --max-time 15 -H 'Content-Type: application/json' \
    -d "{\"email\":\"$email\",\"password\":\"$password\",\"accountType\":\"ADMIN\"}" \
    "$api/api/v1/identity/auth/login" 2>/dev/null) || return 1
  token=$(printf '%s' "$body" | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
  [ -n "$token" ]
}

me() { curl -fsS -o /dev/null --max-time 10 -H "Authorization: Bearer $token" "$api/api/v1/identity/users/me" 2>/dev/null; }

token=""
check "gateway /actuator/health" gateway_up
check "product: GET /api/v1/categories" get_ok /api/v1/categories
check "identity: GET /api/v1/identity/regions/provinces" get_ok /api/v1/identity/regions/provinces
if [ -n "$email" ] && [ -n "$password" ]; then
  # Sign-in is rate limited (10/min per IP): one try every 8 s stays under it.
  check "identity: admin sign-in" login
  check "identity: GET /users/me with the token" me
else
  echo "No IDENTITY_BOOTSTRAP_ADMIN_EMAIL/PASSWORD in $env_file: sign-in checks skipped."
fi
echo "Smoke test passed."
