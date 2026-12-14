#!/usr/bin/env bash
# Copies the application schemas of the shared database (the team's seeded Supabase) into the smoke test's throwaway
# "database" container. The smoke test then runs this commit's migrations and services on real data without touching
# the shared database: the source is read through one pg_dump connection, and everything after that happens on the copy.
#
# Why not point the services at the shared database directly: its session pooler allows 15 clients in total, and the
# stack's eight database-backed services fill it within a minute, locking out every developer until the stack stops.
#
# Usage: deploy/copy-shared-db.sh <docker compose arguments that select the smoke stack>
#   e.g. deploy/copy-shared-db.sh -p smoke --env-file smoke.env -f compose.yaml -f compose.prod.yaml --profile local-db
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

# With -n, pg_dump leaves out every extension not named here, and what uses one then fails to restore: product V7's
# vector columns, the pg_trgm indexes of product V8 and identity V14 (build.yml run 49261235296: "operator class
# public.gin_trgm_ops does not exist"). Add an extension here when a migration starts using one.
extensions=(vector pg_trgm)
for e in "${extensions[@]}"; do schema_args+=(-e "$e"); done

dump=$(mktemp)
errors=$(mktemp)
trap 'rm -f "$dump" "$errors"' EXIT

# The URL goes in as an environment variable, not on the docker command line.
dc "${compose_args[@]}" exec -T -e SMOKE_DB_URL database \
  sh -c 'exec pg_dump --no-owner --no-privileges --no-publications --no-subscriptions --no-comments "$@" -d "$SMOKE_DB_URL"' \
  pg_dump "${schema_args[@]}" > "$dump"
echo "Dumped $(grep -c '^COPY ' "$dump") tables ($(wc -c < "$dump") bytes)"

# The dump creates schema public itself.
dc "${compose_args[@]}" exec -T database psql -v ON_ERROR_STOP=1 -q -U ecommerce -d ecommerce -c 'DROP SCHEMA public CASCADE'
# Not ON_ERROR_STOP: run the whole dump and list every statement that failed, not only the first, so one run shows
# all that needs fixing. Any failure still fails the smoke test.
dc "${compose_args[@]}" exec -T database psql -q -U ecommerce -d ecommerce < "$dump" > /dev/null 2> "$errors" || true
if grep -q 'ERROR:' "$errors"; then
  echo "::error::Restoring the shared database copy failed: $(grep -c 'ERROR:' "$errors") statements" >&2
  grep -v '^NOTICE:' "$errors" >&2
  exit 1
fi
echo "Restored into the throwaway database"
