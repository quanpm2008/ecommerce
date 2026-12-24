#!/usr/bin/env bash
# Fargate runtime contract: see the approved ECS/Fargate plan, runtime step 4.
set +x
set -euo pipefail
umask 077

fail() {
  printf 'Fargate runtime prerequisite failed: %s. Refusing to start application.\n' "$1" >&2
  exit 1
}

[[ $# -ge 2 ]] || fail 'missing guard or application command'
guard=$1
shift
[[ -n "$guard" ]] || fail 'missing startup guard'
(( $# > 0 )) || fail 'missing application command'

service=${APP_SERVICE:-}
runtime=${APP_RUNTIME:-}
[[ -n "$service" ]] || fail 'missing APP_SERVICE'

# This list is an invariant, not caller-configurable: a shortened list cannot
# bypass the required configtree checks in start-service.sh.
case "$service" in
  discovery-service|gateway-service) required= ;;
  identity-service) required='spring.datasource.username spring.datasource.password identity.token.signing-key identity.obligations.service-token identity.internal.clients.cart-service identity.internal.clients.order-service identity.internal.clients.product-service identity.internal.clients.payment-service identity.internal.clients.finance-service identity.internal.clients.notification-service identity.internal.clients.assistant-service' ;;
  assistant-service) required='spring.datasource.username spring.datasource.password assistant.internal.service-token assistant.llm.api-key' ;;
  product-service) required='spring.datasource.username spring.datasource.password internal.security.service-token product.order.service-token product.notification.service-token product.internal.tokens.order product.internal.tokens.cart' ;;
  cart-service) required='spring.datasource.username spring.datasource.password cart.internal.service-token cart.internal.order-token cart.product-token cart.order-token' ;;
  order-service) required='spring.datasource.username spring.datasource.password order.identity.service-token order.product.service-token order.cart.service-token order.payment.service-token order.finance.service-token order.internal.tokens.product order.internal.tokens.cart order.internal.tokens.payment order.internal.tokens.finance order.internal.tokens.identity order.checkout.quote-key' ;;
  payment-service) required='spring.datasource.username spring.datasource.password payment.order.credential payment.identity.service-token payment.internal.order-token payment.internal.finance-token payment.vnpay.tmn-code payment.vnpay.hash-secret' ;;
  finance-service) required='spring.datasource.username spring.datasource.password finance.identity.service-token finance.order.credential finance.payment.credential finance.internal.tokens.order finance.internal.tokens.identity' ;;
  notification-service) required='spring.datasource.username spring.datasource.password notification.internal.service-token notification.internal.clients.identity-service notification.internal.clients.product-service notification.internal.clients.order-service notification.internal.clients.payment-service notification.internal.clients.finance-service' ;;
  *) fail 'unknown APP_SERVICE' ;;
esac

if [[ "${CACHE_REDIS_ENABLED:-false}" == true ]]; then
  [[ "$service" == identity-service || "$service" == product-service ]] || fail 'unexpected Redis client'
  [[ "${SPRING_DATA_REDIS_SSL_ENABLED:-}" == true && "${SPRING_DATA_REDIS_USERNAME:-}" == "$service" && -n "${SPRING_DATA_REDIS_HOST:-}" ]] || fail 'invalid Redis TLS configuration'
  required+=' spring.data.redis.password'
fi

config_dir=/tmp/ecommerce/secrets
mkdir -p /tmp/ecommerce
chmod 700 /tmp/ecommerce
if [[ "$runtime" == spring ]]; then
  mkdir -p "$config_dir"
  chmod 700 "$config_dir"
  if [[ -n "$required" ]]; then
    [[ -n "${CONFIGTREE_MAPPING:-}" ]] || fail 'missing CONFIGTREE_MAPPING'
    jq -e 'type == "object" and all(.[]; type == "string")' >/dev/null <<<"$CONFIGTREE_MAPPING" || fail 'invalid CONFIGTREE_MAPPING JSON'
    expected=$(jq -cRn --arg value "$required" '$value | split(" ") | sort')
    actual=$(jq -c 'keys | sort' <<<"$CONFIGTREE_MAPPING")
    [[ "$actual" == "$expected" ]] || fail 'CONFIGTREE_MAPPING keys do not match required canonical keys'
    while IFS= read -r key; do
      [[ "$key" =~ ^[a-zA-Z0-9_-]+(\.[a-zA-Z0-9_-]+)*$ ]] || fail 'invalid config key path'
      env_name=$(jq -r --arg key "$key" '.[$key]' <<<"$CONFIGTREE_MAPPING")
      expected_env=$(printf 'CONFIG_SECRET_%s' "$key" | tr '[:lower:].-' '[:upper:]__')
      [[ "$env_name" == "$expected_env" && "$env_name" =~ ^CONFIG_SECRET_[A-Z0-9_]+$ ]] || fail 'invalid secret environment mapping'
      if [[ -v "$env_name" ]]; then value=${!env_name}; else value=; fi
      [[ -n "${value//[[:space:]]/}" ]] || fail "missing or blank secret for $key"
      file="$config_dir/$key"
      printf '%s' "$value" > "$file"
      chmod 600 "$file"
    done < <(jq -r 'keys[]' <<<"$CONFIGTREE_MAPPING")
  fi
  # ECS task metadata is the source of truth for awsvpc identity.
  [[ -n "${ECS_CONTAINER_METADATA_URI_V4:-}" ]] || fail 'missing ECS task metadata URI'
  metadata=
  for attempt in 1 2 3; do
    metadata=$(curl --fail --silent --connect-timeout 2 --max-time 5 "${ECS_CONTAINER_METADATA_URI_V4%/}/task" 2>/dev/null) && break
    metadata=
    sleep "$attempt"
  done
  [[ -n "$metadata" ]] || fail 'unable to read ECS task metadata'
  task_ip=$(jq -er '[.Containers[].Networks[]?.IPv4Addresses[]?] | map(select(test("^(10\\.[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}|192\\.168\\.[0-9]{1,3}\\.[0-9]{1,3}|172\\.(1[6-9]|2[0-9]|3[01])\\.[0-9]{1,3}\\.[0-9]{1,3})$") and (split(".") | all(.[]; tonumber <= 255)))) | unique | if length == 1 then .[0] else empty end' <<<"$metadata" 2>/dev/null) || fail 'task metadata must identify exactly one private IPv4 address'
  port=${APP_PORT:-}
  instance_id="${service}:${task_ip}:${port}"
  application_json=${SPRING_APPLICATION_JSON:-'{}'}
  SPRING_APPLICATION_JSON=$(jq -cn --argjson configuration "$application_json" \
    --arg ip "$task_ip" --arg id "$instance_id" --argjson port "$port" --arg service "$service" \
    '$configuration | if type != "object" then error("application configuration must be an object") else . end
     | . * {eureka:{client:{serviceUrl:{defaultZone:"http://discovery-service.ecommerce.internal:8761/eureka/"}},instance:{"ip-address":$ip,"prefer-ip-address":true,"instance-id":$id,"non-secure-port":$port}}}
     | if $service == "discovery-service" then .eureka.client += {"register-with-eureka":false,"fetch-registry":false} else . end' \
    2>/dev/null) || fail 'invalid Spring application JSON or service port'
  export SPRING_APPLICATION_JSON
  export SPRING_CONFIG_IMPORT="configtree:${config_dir}/"
  export CONFIGTREE_DIR="$config_dir"
  export REQUIRED_CONFIG_KEYS="$required"
  export EUREKA_INSTANCE_PREFER_IP_ADDRESS=true
  if [[ -n "$required" ]]; then
    [[ -n "${RDS_CA_BUNDLE_BASE64:-}" ]] || fail 'missing RDS CA bundle'
    ca=/tmp/ecommerce/rds-ca-bundle.pem
    printf '%s' "$RDS_CA_BUNDLE_BASE64" | base64 --decode > "$ca" 2>/dev/null || fail 'invalid RDS CA bundle encoding'
    grep -q -- '-----BEGIN CERTIFICATE-----' "$ca" && grep -q -- '-----END CERTIFICATE-----' "$ca" || fail 'invalid RDS CA bundle certificate'
    keytool -printcert -file "$ca" >/dev/null 2>&1 || fail 'invalid RDS CA bundle certificate'
    [[ -s "$ca" ]] || fail 'empty RDS CA bundle'
    chmod 644 "$ca"
    export RDS_CA_BUNDLE_PATH="$ca"
  fi
elif [[ "$runtime" == simulator ]]; then
  [[ "$service" == payment-service ]] || fail 'simulator must run in payment-service task'
  for name in SIMULATOR_DB_USERNAME SIMULATOR_DB_PASSWORD SIMULATOR_CREDENTIAL SIMULATOR_WEBHOOK_SECRET; do
    if [[ -v "$name" ]]; then value=${!name}; else value=; fi
    [[ -n "${value//[[:space:]]/}" ]] || fail "missing or blank $name"
  done
  [[ "${SIMULATOR_DB_URL:-}" == jdbc:postgresql://* ]] || fail 'invalid or missing SIMULATOR_DB_URL'
  [[ "$SIMULATOR_DB_URL" == *'sslmode=verify-full'* && "$SIMULATOR_DB_URL" == *'sslrootcert=/tmp/ecommerce/rds-ca-bundle.pem'* ]] || fail 'simulator database URL must verify the RDS certificate'
  [[ -n "${RDS_CA_BUNDLE_BASE64:-}" ]] || fail 'missing RDS CA bundle'
  ca=/tmp/ecommerce/rds-ca-bundle.pem
  printf '%s' "$RDS_CA_BUNDLE_BASE64" | base64 --decode > "$ca" 2>/dev/null || fail 'invalid RDS CA bundle encoding'
  grep -q -- '-----BEGIN CERTIFICATE-----' "$ca" && grep -q -- '-----END CERTIFICATE-----' "$ca" || fail 'invalid RDS CA bundle certificate'
  keytool -printcert -file "$ca" >/dev/null 2>&1 || fail 'invalid RDS CA bundle certificate'
  chmod 644 "$ca"
  for name in SIMULATOR_PUBLIC_ORIGIN SIMULATOR_FRONTEND_RETURN_URL; do
    if [[ -v "$name" ]]; then value=${!name}; else value=; fi
    [[ "$value" =~ ^https://[A-Za-z0-9.-]+(:[0-9]+)?(/[A-Za-z0-9._~!$\&\'()*+,;=:@%/-]*)?$ && "$value" != *'..'* && "$value" != *'*'* && "$value" != *','* ]] || fail "HTTPS public URL required for $name"
  done
else
  fail 'APP_RUNTIME must be spring or simulator'
fi

# Configtree inputs and encoded CA are no longer needed after secure files exist.
while IFS= read -r name; do unset "$name"; done < <(compgen -e | grep -E '^(CONFIG_SECRET_|RDS_CA_BUNDLE_BASE64$)' || true)
unset HOST_DATA_MOUNT HOST_MOUNTINFO_FILE SIMULATOR_STATE_FILE 2>/dev/null || true
exec /bin/bash -c "$guard" -- "$@"
