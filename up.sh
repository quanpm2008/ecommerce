#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

# Dev images: the "dev" target compiles the src that compose.yaml mounts. CI builds the default "prod" target instead.
for service in *-service; do
  docker build --network=host --target dev -t "ecommerce-$service" "$service"
done
docker build --network=host -t ecommerce-payment-simulator payment-simulator

docker compose -p ecommerce up -d --no-build
