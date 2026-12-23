#!/usr/bin/env bash
# Smoke test of a running stack through its public API (the gateway): health, public reads from two services, an admin
# sign-in and an authenticated call. Used by deploy/smoke.sh (ci.yml and build.yml) and after every deploy (deploy.yml).
#
# Usage: deploy/smoke-test.sh <api-origin> <env-file>
#        deploy/smoke-test.sh <origin> public
#   api-origin  e.g. http://localhost:8081 or https://api.example.com
#   env-file    the environment's env file; IDENTITY_BOOTSTRAP_ADMIN_EMAIL/PASSWORD are read from it
#   public      AWS behind CloudFront: the storefront is on the same origin, /actuator is not exposed, no admin sign-in
# Exit 0 when every check passes, 1 at the first failure.
set -uo pipefail

api=${1:?api origin}
api=${api%/}
env_file=${2:?env file or public}

if [ "$env_file" != public ]; then
  value() { grep -m1 "^$1=" "$env_file" | cut -d= -f2-; }
  email=$(value IDENTITY_BOOTSTRAP_ADMIN_EMAIL)
  password=$(value IDENTITY_BOOTSTRAP_ADMIN_PASSWORD)
fi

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
admin_forbidden() {
  [ "$(curl -sS -o /dev/null -w '%{http_code}' --max-time 10 -H "Authorization: Bearer $token" \
    "$api/api/v1/assistant/sessions" 2>/dev/null)" = 403 ]
}

storefront() { [[ $(curl -fsS --max-time 10 "$api/" 2>/dev/null) == *'<div id="root"'* ]]; }
# Signed out: 401 from the gateway's security, not a 5xx.
needs_login() { [ "$(curl -sS -o /dev/null -w '%{http_code}' --max-time 10 "$api$1" 2>/dev/null)" = 401 ]; }

if [ "$env_file" = public ]; then
  check "storefront: GET /" storefront
  check "product: GET /api/v1/categories" get_ok /api/v1/categories
  check "product: GET /api/v1/products" get_ok "/api/v1/products?size=1"
  check "identity: GET /api/v1/identity/regions/provinces" get_ok /api/v1/identity/regions/provinces
  check "gateway: GET /api/v1/cart signed out is 401" needs_login /api/v1/cart
  check "gateway: assistant sessions signed out is 401" needs_login /api/v1/assistant/sessions
  echo "Smoke test passed."
  exit 0
fi

token=""
check "gateway /actuator/health" gateway_up
check "product: GET /api/v1/categories" get_ok /api/v1/categories
check "identity: GET /api/v1/identity/regions/provinces" get_ok /api/v1/identity/regions/provinces
if [ -n "$email" ] && [ -n "$password" ]; then
  # Sign-in is rate limited (10/min per IP): one try every 8 s stays under it.
  check "identity: admin sign-in" login
  check "identity: GET /users/me with the token" me
  check "assistant: admin cannot read chat sessions" admin_forbidden
else
  echo "No IDENTITY_BOOTSTRAP_ADMIN_EMAIL/PASSWORD in $env_file: sign-in checks skipped."
fi
echo "Smoke test passed."
