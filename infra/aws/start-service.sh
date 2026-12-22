#!/usr/bin/env bash
# Authority: docs/plans/active/aws-ec2-terraform.md, steps 4–6.
set +x
set -euo pipefail
umask 077

fail() {
  printf 'AWS runtime prerequisite failed: %s. See docs/plans/active/aws-ec2-terraform.md; provision/render the prerequisite before starting.\n' "$1" >&2
  exit 1
}

config_dir=${CONFIGTREE_DIR:-/run/secrets}
for key in ${REQUIRED_CONFIG_KEYS:-}; do
  file="$config_dir/$key"
  [[ -f "$file" && -r "$file" && -s "$file" ]] || fail "missing or unreadable config key $key"
  grep -q '[^[:space:]]' "$file" || fail "empty config key $key"
done
for key in ${REQUIRED_ENV_KEYS:-}; do
  value=${!key:-}
  [[ -n "${value//[[:space:]]/}" ]] || fail "missing environment key $key"
done
for key in ${REQUIRED_HTTPS_ENV_KEYS:-}; do
  value=${!key:-}
  [[ "$value" == https://?* && "$value" != *'*'* && "$value" != *','* && "$value" != *[[:space:]]* ]] || fail "HTTPS URL required for $key"
done

if [[ -n "${HOST_DATA_MOUNT:-}" ]]; then
  mountinfo=${HOST_MOUNTINFO_FILE:-/run/host-mountinfo}
  [[ -r "$mountinfo" ]] || fail "host mount table unavailable for $HOST_DATA_MOUNT"
  awk -v target="$HOST_DATA_MOUNT" '
    $5 == target && / - (ext4|xfs) / { mounted = 1 }
    END { exit !mounted }
  ' "$mountinfo" || fail "data filesystem not mounted at $HOST_DATA_MOUNT; refusing to start writer"
fi

(( $# > 0 )) || fail 'missing runtime command'
exec "$@"
