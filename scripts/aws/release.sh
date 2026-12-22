#!/usr/bin/env bash
# Publish immutable images and the exact Kafka host runtime bundle for one SHA.
set -euo pipefail
umask 077

usage() {
  cat <<'EOF'
Usage: scripts/aws/release.sh --outputs FILE --release 40_HEX_SHA [--secret-arns FILE] [--profile NAME]

Requires Docker, AWS CLI, jq, Terraform outputs, and production Dockerfiles.
Publishes nine Spring services, payment-simulator, and one DB-bootstrap image
with immutable SHA tags, then uploads a checksummed Kafka runtime bundle. It
never registers task definitions, changes ECS desired counts, or applies Terraform.
The output must contain exact runtime-secret ARNs and public RDS CA, or pass
--secret-arns FILE containing runtime_secret_arns and db_password_parameter_arns
from bootstrap-secrets.py. Works before or after enable_applications=true.
EOF
}
fail() { printf 'release failed: %s\n' "$1" >&2; exit 2; }
outputs= release= profile= secret_arns=
while (($#)); do
  case "$1" in
    --outputs) (($# >= 2)) || { usage >&2; exit 2; }; outputs=$2; shift 2 ;;
    --release) (($# >= 2)) || { usage >&2; exit 2; }; release=$2; shift 2 ;;
    --profile) (($# >= 2)) || { usage >&2; exit 2; }; profile=$2; shift 2 ;;
    --secret-arns) (($# >= 2)) || { usage >&2; exit 2; }; secret_arns=$2; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
  esac
done
[[ -n "$outputs" && -f "$outputs" ]] || fail 'a Terraform output -json file is required'
[[ "$release" =~ ^[0-9a-f]{40}$ ]] || fail 'release must be a 40-character lowercase commit SHA'
for tool in aws docker jq sha256sum git date; do command -v "$tool" >/dev/null || fail "required command unavailable: $tool"; done
root=$(cd "$(dirname "$0")/../.." && pwd)
region=$(jq -er '.region.value' "$outputs") || fail 'missing Terraform region'
account=$(jq -er '.aws_account_id.value' "$outputs") || fail 'missing target AWS account'
forecast=$(jq -er '.forecast_total_usd.value' "$outputs") || fail 'missing all-in cost forecast'
enabled=$(jq -r 'if (.enable_applications.value|type) == "boolean" then .enable_applications.value else "invalid" end' "$outputs") || fail 'missing applications stage flag'
[[ "$enabled" != invalid ]] || fail 'invalid applications stage flag'
[[ "$region" == ap-southeast-1 && "$account" =~ ^[0-9]{12}$ ]] || fail 'invalid target account or region'
awk -v cost="$forecast" 'BEGIN { if (cost <= 0 || cost > 150) exit 1 }' || fail 'all-in forecast must be >0 and <=150 USD'
start_at=$(jq -er '.project_start_at.value' "$outputs") || fail 'missing approved project start'
end_at=$(jq -er '.project_end_at.value' "$outputs") || fail 'missing approved project end'
start_epoch=$(date -u -d "$start_at" +%s) || fail 'invalid project_start_at'
end_epoch=$(date -u -d "$end_at" +%s) || fail 'invalid project_end_at'
now_epoch=$(date -u +%s)
(( now_epoch >= start_epoch && now_epoch < end_epoch )) || fail 'release is outside the approved project window'
access_mode=$(jq -r 'if has("access_mode") then .access_mode.value else "public" end' "$outputs") || fail 'invalid access_mode'
case "$access_mode" in
  public)
    domain=$(jq -er '.domain_name.value' "$outputs") || fail 'missing valid operator-owned domain'
    [[ "$domain" =~ ^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$ ]] || fail 'missing valid operator-owned domain'
    case "$domain" in *.localhost|localhost|*.example|*.example.com|*.example.net|*.example.org|*.test) fail 'refusing placeholder domain' ;; esac
    ;;
  ssm)
    jq -e '(.domain_name.value? == null) and (.edge.value.api_origin == "https://localhost:8443") and (.edge.value.pay_origin == "https://localhost:8444") and (.edge.value.ssm_target_instance_id|type=="string" and length>0) and (.hosts.value.d.instance_id|type=="string" and length>0) and (.edge.value.ssm_target_instance_id == .hosts.value.d.instance_id) and (.edge.value.alb_arn == null) and (.edge.value.listener_arn == null)' "$outputs" >/dev/null || fail 'SSM access requires no domain/ALB and exact loopback origins with Kafka host D as target'
    ;;
  cloudfront)
    jq -e '
      .edge.value as $e |
      (.domain_name.value? == null) and
      ($e.cloudfront_domain_name | type == "string" and test("^[a-z0-9]+[.]cloudfront[.]net$")) and
      ($e.api_origin == ("https://" + $e.cloudfront_domain_name)) and
      ($e.pay_origin == $e.api_origin) and
      ($e.alb_scheme == "internal") and ($e.listener_port == 80) and
      (($e.maintenance_priority // 1) == 1) and
      (["cloudfront_distribution_id", "vpc_origin_id", "alb_arn", "alb_security_group_id",
        "listener_arn", "maintenance_rule_arn", "gateway_target_group_arn", "simulator_target_group_arn"] |
        all(.[]; . as $key | $e[$key] | type == "string" and length > 0))
    ' "$outputs" >/dev/null || fail 'CloudFront access requires exact default-domain HTTPS origins and a private gated VPC origin'
    ;;
  api_gateway)
    jq -e '
      .edge.value as $e |
      (.domain_name.value? == null) and
      ($e.api_gateway_endpoint | type == "string" and test("^https://[a-z0-9]+[.]execute-api[.]ap-southeast-1[.]amazonaws[.]com$")) and
      ($e.api_gateway_endpoint == ("https://" + $e.api_gateway_id + ".execute-api.ap-southeast-1.amazonaws.com")) and
      ($e.certificate_arn == null) and
      ($e.api_origin == $e.api_gateway_endpoint) and ($e.pay_origin == $e.api_gateway_endpoint) and
      ($e.alb_scheme == "internal") and ($e.listener_port == 80) and ($e.maintenance_priority == 1) and
      ($e.ssm_target_instance_id == .hosts.value.d.instance_id) and
      ($e.ssm_remote_hosts == {"gateway":"gateway-service.ecommerce.internal","simulator":"payment-service.ecommerce.internal"}) and
      (($e.trusted_cidrs|type) == "array" and ($e.trusted_cidrs|length) > 0) and
      (["api_gateway_id", "api_gateway_vpc_link_id", "api_gateway_integration_id", "api_gateway_vpc_link_security_group_id",
        "alb_arn", "alb_security_group_id", "listener_arn", "maintenance_rule_arn",
        "gateway_target_group_arn", "simulator_target_group_arn", "vpc_id"] |
        all(.[]; . as $key | $e[$key] | type == "string" and length > 0))
    ' "$outputs" >/dev/null || fail 'API Gateway access requires exact execute-api HTTPS origins and a private gated VPC origin'
    ;;
  *) fail 'access_mode must be public, ssm, cloudfront or api_gateway' ;;
esac
ca_contract=$(jq -er '.rds_ca_bundle_base64.value|type=="string" and length>0' "$outputs") || fail 'public RDS CA bundle missing'
[[ "$ca_contract" == true ]] || fail 'public RDS CA bundle missing'
arn_prefix="arn:aws:ssm:$region:$account:parameter/"
if [[ -n "$secret_arns" ]]; then
  [[ -f "$secret_arns" ]] || fail 'bootstrap secret ARN file is unavailable'
  jq -e --arg prefix "$arn_prefix" '
    (.db_password_parameter_arns|type=="object" and (keys|sort)==["cart_app","finance_app","identity_app","notification_app","order_app","payment_app","product_app","simulator_app"]) and
    ([.db_password_parameter_arns[]] | all(type=="string" and startswith($prefix) and length>($prefix|length))) and
    (.runtime_secret_arns|type=="object" and (keys|sort)==["cart-service","finance-service","identity-service","notification-service","order-service","payment-service","payment-simulator","product-service"]) and
    ([.runtime_secret_arns[] | type=="object" and length>0 and ([.[]] | all(type=="string" and startswith($prefix) and length>($prefix|length)))] | all)
  ' "$secret_arns" >/dev/null || fail 'bootstrap secret ARN file has invalid or mismatched account/region mappings'
fi
if jq -e --arg prefix "$arn_prefix" '
    (.bootstrap_runtime_secret_arns.value|type=="object" and (keys|sort)==["cart_app","finance_app","identity_app","notification_app","order_app","payment_app","product_app","simulator_app"]) and
    ([.bootstrap_runtime_secret_arns.value[]] | all(type=="string" and startswith($prefix) and length>($prefix|length))) and
    (.runtime_secret_arns.value|type=="object" and (keys|sort)==["cart-service","finance-service","identity-service","notification-service","order-service","payment-service","payment-simulator","product-service"]) and
    ([.runtime_secret_arns.value[] | type=="object" and length>0 and ([.[]] | all(type=="string" and startswith($prefix) and length>($prefix|length)))] | all)
  ' "$outputs" >/dev/null 2>&1; then
  :
elif [[ -n "$secret_arns" ]]; then
  :
else
  fail 'exact SSM runtime and database secret ARN maps are required (use --secret-arns FILE for bootstrap-secrets.py output)'
fi
expected_release=$(jq -er '.image_release.value' "$outputs") || fail 'missing image_release'
[[ "$expected_release" == "$release" ]] || fail 'release SHA does not match Terraform image_release'
head_sha=$(git -C "$root" rev-parse HEAD) || fail 'cannot read checked-out commit'
[[ "$head_sha" == "$release" ]] || fail 'release SHA must exactly match checked-out HEAD'
[[ -z "$(git -C "$root" status --porcelain --untracked-files=all)" ]] || fail 'refusing to publish a dirty or untracked checkout'
obs_dir="$root/infra/aws/observability"
pins="$obs_dir/versions.json"
adot_version=$(jq -er '.adot.version | select(test("^[0-9]+[.][0-9]+[.][0-9]+$"))' "$pins") || fail 'invalid ADOT version pin'
adot_sha=$(jq -er '.adot.sha256 | select(test("^[0-9a-f]{64}$"))' "$pins") || fail 'invalid ADOT checksum pin'
for kind in sanitizer cwagent; do
  repository=$(jq -er --arg kind "$kind" '.observability.value.image_repositories[$kind]' "$outputs") || fail "missing observability repository: $kind"
  [[ "$repository" == "$account.dkr.ecr.$region.amazonaws.com/"* ]] || fail "observability repository account/region mismatch: $kind"
  jq -e --arg kind "$kind" '.[$kind].image | test("@sha256:[0-9a-f]{64}$")' "$pins" >/dev/null || fail "invalid collector base pin: $kind"
done
aws_args=(--region "$region"); [[ -z "$profile" ]] || aws_args+=(--profile "$profile")
identity=$(aws "${aws_args[@]}" sts get-caller-identity --output json) || fail 'cannot verify AWS caller identity'
[[ "$(jq -r .Account <<<"$identity")" == "$account" ]] || fail 'AWS caller account differs from Terraform target'

services=(discovery-service gateway-service identity-service product-service cart-service order-service payment-service finance-service notification-service payment-simulator)
manifest=$(mktemp)
artifact_dir=$(mktemp -d)
cleanup() { rm -f "$manifest"; rm -rf "$artifact_dir"; }
trap cleanup EXIT
printf '{"release":"%s","region":"%s","account":"%s","images":{' "$release" "$region" "$account" >"$manifest"
first=1
for service in "${services[@]}"; do
  repository=$(jq -er --arg name "$service" '.image_repositories.value[$name]' "$outputs") || fail "missing ECR repository for $service"
  [[ "$repository" == "$account.dkr.ecr.$region.amazonaws.com/"* ]] || fail "repository account/region mismatch for $service"
  repository_name=${repository#*.amazonaws.com/}
  if [[ "$service" == payment-simulator ]]; then context="$root/payment-simulator"; else context="$root/$service"; fi
  [[ -f "$context/Dockerfile" ]] || fail "production Dockerfile missing for $service"
  build_args=()
  if [[ "$service" != payment-simulator ]]; then
    build_args=(--build-arg "ADOT_VERSION=$adot_version" --build-arg "ADOT_SHA256=$adot_sha")
  fi
  docker build --pull "${build_args[@]}" -f "$context/Dockerfile" -t "$repository:$release" "$context" >/dev/null || fail "image build failed for $service"
  aws "${aws_args[@]}" ecr get-login-password | docker login --username AWS --password-stdin "${repository%%/*}" >/dev/null || fail 'ECR login failed'
  docker push "$repository:$release" >/dev/null || fail "image push failed for $service"
  digest=$(aws "${aws_args[@]}" ecr describe-images --repository-name "$repository_name" --image-ids imageTag="$release" --query 'imageDetails[0].imageDigest' --output text) || fail "digest resolution failed for $service"
  [[ "$digest" =~ ^sha256:[0-9a-f]{64}$ ]] || fail "invalid immutable digest for $service"
  (( first )) || printf ',' >>"$manifest"; first=0
  printf '"%s":{"repository":"%s","digest":"%s"}' "$service" "$repository" "$digest" >>"$manifest"
done
bootstrap_repo=$(jq -er '.bootstrap_repository.value' "$outputs") || fail 'missing bootstrap ECR repository'
[[ "$bootstrap_repo" == "$account.dkr.ecr.$region.amazonaws.com/"* ]] || fail 'bootstrap repository account/region mismatch'
bootstrap_context="$root/infra/aws/bootstrap"
[[ -f "$bootstrap_context/Dockerfile" ]] || fail 'bootstrap image Dockerfile missing'
docker build --pull -f "$bootstrap_context/Dockerfile" -t "$bootstrap_repo:$release" "$root" >/dev/null || fail 'bootstrap image build failed'
aws "${aws_args[@]}" ecr get-login-password | docker login --username AWS --password-stdin "${bootstrap_repo%%/*}" >/dev/null || fail 'ECR login failed'
docker push "$bootstrap_repo:$release" >/dev/null || fail 'bootstrap image push failed'
bootstrap_repository_name=${bootstrap_repo#*.amazonaws.com/}
bootstrap_digest=$(aws "${aws_args[@]}" ecr describe-images --repository-name "$bootstrap_repository_name" --image-ids imageTag="$release" --query 'imageDetails[0].imageDigest' --output text) || fail 'bootstrap digest resolution failed'
[[ "$bootstrap_digest" =~ ^sha256:[0-9a-f]{64}$ ]] || fail 'invalid bootstrap image digest'
printf '},"bootstrap":{"repository":"%s","digest":"%s"},"observability_images":{' "$bootstrap_repo" "$bootstrap_digest" >>"$manifest"
first=1
for kind in sanitizer cwagent; do
  repo=$(jq -er --arg kind "$kind" '.observability.value.image_repositories[$kind]' "$outputs")
  base_image=$(jq -er --arg kind "$kind" '.[$kind].image' "$pins")
  docker build --pull --platform linux/amd64 --build-arg "BASE_IMAGE=$base_image" \
    -f "$obs_dir/$kind/Dockerfile" -t "$repo:$release" "$obs_dir/$kind" >/dev/null || fail "collector build failed: $kind"
  docker push "$repo:$release" >/dev/null || fail "collector push failed: $kind"
  digest=$(aws "${aws_args[@]}" ecr describe-images --repository-name "${repo#*.amazonaws.com/}" --image-ids imageTag="$release" --query 'imageDetails[0].imageDigest' --output text) || fail "collector digest resolution failed: $kind"
  [[ "$digest" =~ ^sha256:[0-9a-f]{64}$ ]] || fail "invalid collector digest: $kind"
  (( first )) || printf ',' >>"$manifest"; first=0
  printf '"%s":{"repository":"%s","digest":"%s"}' "$kind" "$repo" "$digest" >>"$manifest"
done
printf '}}\n' >>"$manifest"

runtime="$artifact_dir/runtime"
mkdir -p "$runtime"
cp "$root/infra/aws/compose.d.yaml" "$root/infra/aws/start-service.sh" "$runtime/"
(cd "$runtime" && sha256sum compose.d.yaml start-service.sh >SHA256SUMS)
artifacts=$(jq -er '.artifacts_bucket.value' "$outputs") || fail 'missing artifacts bucket'
for file in "$runtime/compose.d.yaml" "$runtime/start-service.sh" "$runtime/SHA256SUMS"; do
  key="runtime/d/$release/$(basename "$file")"
  aws "${aws_args[@]}" s3api put-object --bucket "$artifacts" --key "$key" --body "$file" --if-none-match '*' >/dev/null || fail "immutable Kafka runtime artifact upload failed: $(basename "$file")"
done
aws "${aws_args[@]}" s3api put-object --bucket "$artifacts" --key "releases/$release/manifest.json" --body "$manifest" --content-type application/json --if-none-match '*' >/dev/null || fail 'immutable release manifest upload failed'
printf 'Published immutable release %s; manifest: s3://%s/releases/%s/manifest.json\n' "$release" "$artifacts" "$release"
