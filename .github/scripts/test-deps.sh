#!/usr/bin/env bash
# Starts what a service's tests expect to find already running on this machine, and prints the settings those tests
# read (appended to $GITHUB_ENV in Actions). These services' tests do not start their own containers (unlike identity,
# cart and notification, which use Testcontainers), so on a bare CI runner they fail with "Missing test setting" or
# "Connection refused" rather than on a real defect.
#
# Usage: .github/scripts/test-deps.sh <service>          (from the repository root)
#        .github/scripts/test-deps.sh down               (remove the containers)
#
# Everything runs in one network namespace, that of the "ci-deps" container, which publishes the ports on the host:
# the runner reaches them at localhost, and a container started with --network container:ci-deps sees the same
# localhost (how to run these tests in a Java 21 container on a machine with another JDK).
#   PostgreSQL 16 + pgvector  localhost:5432  user/password ecommerce; databases ecommerce (product),
#                                             finance_test_ci, order_test_ci, payment_test_ci
#   Kafka (KRaft, 1 node)     localhost:9092
#   ElasticMQ (SQS)           localhost:9324
set -euo pipefail

service=${1:?service name, or down}
names=(ci-deps-sqs ci-deps-kafka ci-deps)

if [ "$service" = down ]; then
  docker rm -f "${names[@]}" >/dev/null 2>&1 || true
  exit 0
fi

case "$service" in
  finance-service)  need=(postgres kafka) ;;
  order-service)    need=(postgres kafka sqs) ;;
  payment-service)  need=(postgres kafka) ;;
  product-service)  need=(postgres) ;;
  *) echo "$service: no test dependencies"; exit 0 ;;
esac
has() { [[ " ${need[*]} " == *" $1 "* ]]; }

# The images compose.yaml uses, except PostgreSQL: order's tests insist on major version 16, product's need pgvector.
# Spring keeps every cached test context's connection pool open (10 each), past PostgreSQL's default of 100 clients.
docker run -d --name ci-deps -p 5432:5432 -p 9092:9092 -p 9324:9324 \
  -e POSTGRES_USER=ecommerce -e POSTGRES_PASSWORD=ecommerce -e POSTGRES_DB=ecommerce \
  pgvector/pgvector:pg16 -c max_connections=500 >/dev/null
if has kafka; then
  docker run -d --name ci-deps-kafka --network container:ci-deps apache/kafka:4.4.0 >/dev/null
fi
if has sqs; then
  docker run -d --name ci-deps-sqs --network container:ci-deps softwaremill/elasticmq-native:1.7.1 >/dev/null
fi

wait_for() {
  local what=$1; shift
  for _ in $(seq 60); do
    if "$@" >/dev/null 2>&1; then echo "$what ready" >&2; return 0; fi
    sleep 2
  done
  echo "$what did not start" >&2
  for n in "${names[@]}"; do docker logs --tail 50 "$n" 2>&1 || true; done  # docker logs takes one container
  return 1
}
psql() { docker exec -i ci-deps psql -v ON_ERROR_STOP=1 -q -U ecommerce "$@"; }

# pg_isready passes once during the image's init run too, so also wait for a real query through TCP.
wait_for PostgreSQL docker exec ci-deps psql -h 127.0.0.1 -U ecommerce -d ecommerce -c 'select 1'
# Each service's tests refuse a database whose name does not mark it as theirs.
psql -d ecommerce -c 'create database finance_test_ci' -c 'create database order_test_ci' -c 'create database payment_test_ci'
if [ "$service" = product-service ]; then
  # product-service's migrations expect its base tables to exist (docs/plans/active/cicd-pipeline.md); its
  # Testcontainers tests load the same script.
  psql -d ecommerce < product-service/src/test/resources/test-base-schema.sql
fi
if has kafka; then
  wait_for Kafka docker exec ci-deps-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list
fi
if has sqs; then
  wait_for ElasticMQ curl -fsS "http://localhost:9324/?Action=ListQueues"
fi

out=${GITHUB_ENV:-/dev/stdout}
case "$service" in
  finance-service)
    {
      echo "SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/finance_test_ci"
      echo "SPRING_DATASOURCE_USERNAME=ecommerce"
      echo "SPRING_DATASOURCE_PASSWORD=ecommerce"
      echo "FINANCE_TEST_KAFKA_BOOTSTRAP=localhost:9092"
    } >> "$out" ;;
  order-service)
    {
      echo "ORDER_TEST_DATABASE_URL=jdbc:postgresql://localhost:5432/order_test_ci"
      echo "ORDER_TEST_DATABASE_USER=ecommerce"
      echo "ORDER_TEST_DATABASE_PASSWORD=ecommerce"
      echo "ORDER_TEST_KAFKA_BOOTSTRAP=127.0.0.1:9092"
      echo "ORDER_TEST_SQS_ENDPOINT=http://127.0.0.1:9324"
      # The SQS client's default credential chain needs a key; ElasticMQ accepts any.
      echo "AWS_ACCESS_KEY_ID=ci"
      echo "AWS_SECRET_ACCESS_KEY=ci"
      echo "AWS_REGION=us-east-1"
    } >> "$out" ;;
  payment-service)
    {
      echo "SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/payment_test_ci"
      echo "SPRING_DATASOURCE_USERNAME=ecommerce"
      echo "SPRING_DATASOURCE_PASSWORD=ecommerce"
      echo "PAYMENT_TEST_KAFKA_SERVERS=localhost:9092"
    } >> "$out" ;;
  product-service)
    : ;; # application.properties' default datasource, localhost:5432/ecommerce
esac
