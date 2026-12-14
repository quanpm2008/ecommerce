#!/usr/bin/env bash
# The smoke test of a set of service images: starts the whole stack from them (compose.yaml + compose.prod.yaml,
# throwaway secrets from deploy/ci-env.sh, a throwaway database) and checks it through the gateway
# (deploy/smoke-test.sh). One script for both places it runs, so they cannot drift apart:
#   ci.yml     on a pull request, with images built from the PR on the runner (not pushed)
#   build.yml  after a merge, with the images it pushed to GHCR (the ones a deploy uses)
#
# Usage: deploy/smoke.sh <command> [image tag]
#   up <tag>  start the database, load a copy of the shared one (SMOKE_DB_URL) or prepare an empty one, then start
#             every service and wait until all are healthy. A service image already in Docker
#             (IMAGE_REGISTRY/<service>:<tag>) is used as is, any other is pulled.
#   test      the smoke test through the gateway, http://localhost:8081
#   logs      container states and each service's last 300 log lines, into smoke-logs/
#   down      stop the stack and delete its volumes
#   apps      list the service images the stack needs, one per line (what ci.yml builds)
# Environment:
#   IMAGE_REGISTRY  default ghcr.io/<owner>/<repo> of GITHUB_REPOSITORY
#   SMOKE_DB_URL    optional, the shared database to copy (deploy/copy-shared-db.sh); without it the database is empty
set -euo pipefail
cd "$(dirname "$0")/.."

apps=(discovery-service cart-service gateway-service finance-service identity-service notification-service
  order-service payment-service payment-simulator product-service assistant-service)
infra=(object-storage opensearch kafka sqs database)
services=("${apps[@]}" "${infra[@]}")
env_file=smoke.env
logs_dir=smoke-logs
compose_args=(-p smoke --env-file "$env_file" -f compose.yaml -f compose.prod.yaml --profile local-db)

dc() { docker compose "${compose_args[@]}" "$@"; }

registry() {
  if [ -n "${IMAGE_REGISTRY:-}" ]; then echo "$IMAGE_REGISTRY"; return; fi
  local repo=${GITHUB_REPOSITORY:?set IMAGE_REGISTRY or GITHUB_REPOSITORY}
  echo "ghcr.io/${repo,,}"
}

# logs and down need an env file only for compose to read its files; the values do not matter then.
need_env() {
  [ -f "$env_file" ] || bash deploy/ci-env.sh "$(registry)" unused > "$env_file"
}

case "${1:-}" in
  up)
    tag=${2:?image tag, e.g. sha-9b64a29}
    bash deploy/ci-env.sh "$(registry)" "$tag" > "$env_file"
    echo "Images: $(registry)/<service>:$tag"
    pull=("${infra[@]}")
    for s in "${apps[@]}"; do
      docker image inspect "$(registry)/$s:$tag" > /dev/null 2>&1 || pull+=("$s")
    done
    dc pull --quiet "${pull[@]}"
    dc up -d --wait database
    if [ -n "${SMOKE_DB_URL:-}" ]; then
      bash deploy/copy-shared-db.sh "${compose_args[@]}"
    else
      echo "::warning::SMOKE_DB_URL secret not set: smoke test on an empty database"
      # WORKAROUND: product-service's migrations do not create its base tables (categories, products, reviews; they
      # came from the old ddl-auto=update), so it cannot start on an empty database. Create them as its tests do,
      # until product-service gets a baseline migration (docs/plans/active/cicd-pipeline.md).
      dc exec -T database psql -v ON_ERROR_STOP=1 -q -U ecommerce -d ecommerce \
        < product-service/src/test/resources/test-base-schema.sql
    fi
    dc up -d --wait --wait-timeout 900 "${services[@]}"
    dc ps
    ;;
  test)
    [ -f "$env_file" ] || { echo "No $env_file: start the stack first (deploy/smoke.sh up <tag>)" >&2; exit 1; }
    bash deploy/smoke-test.sh http://localhost:8081 "$env_file"
    ;;
  logs)
    need_env
    mkdir -p "$logs_dir"
    dc ps -a > "$logs_dir/ps.txt"
    for s in "${services[@]}"; do
      dc logs --no-color --tail 300 "$s" > "$logs_dir/$s.log" 2>&1 || true
    done
    echo "Logs in $logs_dir/"
    ;;
  down)
    need_env
    dc down -v
    ;;
  apps)
    printf '%s\n' "${apps[@]}"
    ;;
  *)
    sed -n '8,18p' "$0" >&2
    exit 2
    ;;
esac
