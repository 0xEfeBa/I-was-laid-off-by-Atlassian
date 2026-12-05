#!/usr/bin/env bash
set -uo pipefail

cd "$(dirname "$0")"
STATE=${STATE:-.state}
RESULTS="$STATE/results-$(date +%Y%m%d-%H%M%S).log"
SUMMARY=()

step() {
  local name=$1 started outcome
  shift
  if [[ -n "${ONLY:-}" && ",$ONLY," != *",$name,"* ]]; then
    return
  fi
  started=$(date +%s)
  echo "=== $name started at $(date +%H:%M:%S)" | tee -a "$RESULTS"
  if "$@" 2>&1 | tee -a "$RESULTS"; then
    outcome=passed
  else
    outcome=FAILED
  fi
  echo "=== $name $outcome in $(( $(date +%s) - started )) s" | tee -a "$RESULTS"
  SUMMARY+=("$name: $outcome in $(( $(date +%s) - started )) s")
}

step status ./regions.sh status
step exposed ./regions.sh exposed
step measure ./regions.sh measure
for region in eu us ap; do
  step "test $region" ./regions.sh test "$region"
  step "heal $region" ./regions.sh heal "$region"
  step "test-db $region" ./regions.sh test-db "$region"
  step "heal $region" ./regions.sh heal "$region"
done
step "partition eu" ./scenarios.sh partition eu
step "failover-load eu" ./scenarios.sh failover-load eu
step "quorum ap" ./scenarios.sh quorum ap
step "control-plane us" ./scenarios.sh control-plane us
step security ./scenarios.sh security
step "rolling us" ./scenarios.sh rolling us
step lossy ./scenarios.sh lossy
step "disk-full eu" ./scenarios.sh disk-full eu
step load ./regions.sh load
step soak ./scenarios.sh soak

{
  echo
  echo "Summary"
  printf '  %s\n' "${SUMMARY[@]}"
  echo "Full log: deploy/hetzner/$RESULTS"
} | tee -a "$RESULTS"
