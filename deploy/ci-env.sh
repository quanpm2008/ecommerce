#!/usr/bin/env bash
# Writes a throwaway env file for compose.prod.yaml to stdout: the smoke test (deploy/smoke.sh, ci.yml and build.yml) runs
# the whole stack with it. Every secret it makes up is random and lives only for that run; nothing here is fit for a real
# environment (use .env.prod.example).
#
# Usage: deploy/ci-env.sh <image-registry> <image-tag> > ci.env
set -euo pipefail
cd "$(dirname "$0")/.."

registry=${1:?image registry, e.g. ghcr.io/quanpm2008/ecommerce}
tag=${2:?image tag, e.g. sha-abc1234}

rand() { openssl rand -hex 24; }

echo "IMAGE_REGISTRY=$registry"
echo "IMAGE_TAG=$tag"
# The frontend image is not started by the smoke test; compose only needs a value to read the file.
echo "FRONTEND_IMAGE=unused"
echo "PUBLIC_APP_ORIGIN=http://localhost:3000"
echo "PUBLIC_API_ORIGIN=http://localhost:8081"
echo "PUBLIC_MEDIA_ORIGIN=http://localhost:8333"
echo "PUBLIC_PAYMENT_ORIGIN=http://localhost:8089"
# Always the throwaway "database" container (profile local-db); build.yml may have loaded a copy of the shared
# database into it first, so it runs that database's major version (Supabase: PostgreSQL 17).
echo "POSTGRES_IMAGE=pgvector/pgvector:pg17"
echo "DB_JDBC_URL=jdbc:postgresql://database:5432/ecommerce"
echo "DB_USERNAME=ecommerce"
echo "DB_PASSWORD=ecommerce"
# identity-service's bootstrap creates this admin in the throwaway database (empty or copied) for the smoke test.
echo "IDENTITY_BOOTSTRAP_ADMIN_EMAIL=smoke-admin@example.test"
echo "IDENTITY_BOOTSTRAP_ADMIN_PASSWORD=Smoke1$(rand | cut -c1-12)"
key=$(openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 2>/dev/null)
printf 'IDENTITY_TOKEN_SIGNING_KEY="%s"\n' "$key"
# A runner has 2-4 CPUs for 11 JVMs and OpenSearch: smaller heaps, C1 only (faster start), and a longer grace before "unhealthy".
echo "JAVA_OPTS=-Xms32m -Xmx256m -XX:+UseSerialGC -XX:TieredStopAtLevel=1"
echo "HEALTH_START_PERIOD=300s"

# Every service-to-service token listed in .env.prod.example gets a random value (compose hands each to both ends).
# TOKEN may sit anywhere in the name (IDENTITY_INTERNAL_TOKEN_CART); the signing key above is not a token.
grep -oE '^[A-Z0-9_]*TOKEN[A-Z0-9_]*=' .env.prod.example | grep -v '^IDENTITY_TOKEN_SIGNING_KEY=' | while read -r name; do
  echo "${name}$(rand)"
done
echo "ORDER_CHECKOUT_QUOTE_KEY=$(rand)"
echo "PAYMENT_PROVIDER_CREDENTIAL=$(rand)"
echo "PAYMENT_PROVIDER_WEBHOOK_SECRET=$(rand)"
