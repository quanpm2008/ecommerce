#!/usr/bin/env bash
# Copies the application schemas of the shared database (the team's seeded Supabase) into the smoke test's throwaway
# "database" container. The smoke test then runs this commit's migrations and services on real data without touching
# the shared database: the source is read through one pg_dump connection, and everything after that happens on the copy.
#
# Why not point the services at the shared database directly: its session pooler allows 15 clients in total, and the
# stack's eight database-backed services fill it within a minute, locking out every developer until the stack stops.
#
# Usage: deploy/copy-shared-db.sh <docker compose arguments that select the smoke stack>
#   e.g. deploy/copy-shared-db.sh -p smoke --env-file ci.env -f compose.yaml -f compose.prod.yaml --profile local-db
# Source: SMOKE_DB_URL, postgresql://<user>:<password>@<host>:<port>/<db>?sslmode=require (percent-encode any special
# character in the password). The "database" service must be running and empty, on the source's PostgreSQL major
# version (POSTGRES_IMAGE), since pg_dump runs inside it.
set -euo pipefail

: "${SMOKE_DB_URL:?}"

dc() { docker compose "$@"; }
compose_args=("$@")

# One schema per service (DEVELOPMENT.md "Database"); Supabase's own schemas (auth, storage, ...) are left out.
schemas=(identity public cart orders payment_service payment_simulator finance notification)
schema_args=()
for s in "${schemas[@]}"; do schema_args+=(-n "$s"); done

dump=$(mktemp)
trap 'rm -f "$dump"' EXIT

# The URL goes in as an environment variable, not on the docker command line.
dc "${compose_args[@]}" exec -T -e SMOKE_DB_URL database \
  sh -c 'exec pg_dump --no-owner --no-privileges --no-publications --no-subscriptions --no-comments "$@" -d "$SMOKE_DB_URL"' \
  pg_dump "${schema_args[@]}" -e vector > "$dump"
echo "Dumped $(grep -c '^COPY ' "$dump") tables ($(wc -c < "$dump") bytes)"

# The dump creates schema public itself.
dc "${compose_args[@]}" exec -T database psql -v ON_ERROR_STOP=1 -q -U ecommerce -d ecommerce -c 'DROP SCHEMA public CASCADE'
dc "${compose_args[@]}" exec -T database psql -v ON_ERROR_STOP=1 -q -U ecommerce -d ecommerce < "$dump" > /dev/null
echo "Restored into the throwaway database"
