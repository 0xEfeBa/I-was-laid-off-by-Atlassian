#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/../hetzner"
STATE=${STATE:-.state-local}
SSH_OPTS=(-i "$STATE/id_ed25519" -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile="$STATE/known_hosts"
  -o ConnectTimeout=10 -o LogLevel=ERROR)

wg_ip() {
  case $1 in eu) echo 10.66.0.1 ;; us) echo 10.66.0.2 ;; ap) echo 10.66.0.3 ;; esac
}

round_trip() {
  case "$1-$2" in
    eu-us|us-eu) echo 90 ;;
    eu-ap|ap-eu) echo 160 ;;
    us-ap|ap-us) echo 220 ;;
  esac
}

remote() {
  ssh "${SSH_OPTS[@]}" "root@$(cat "$STATE/ip-$1")" "$2"
}

on() {
  local region peer band commands
  for region in eu us ap; do
    commands="tc qdisc del dev wg0 root 2>/dev/null || true
tc qdisc add dev wg0 root handle 1: prio bands 3 priomap 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2 2"
    band=1
    for peer in eu us ap; do
      if [[ "$peer" != "$region" ]]; then
        commands+="
tc qdisc add dev wg0 parent 1:$band handle ${band}0: netem delay $(( $(round_trip "$region" "$peer") / 2 ))ms
tc filter add dev wg0 parent 1: protocol ip prio 1 u32 match ip dst $(wg_ip "$peer")/32 flowid 1:$band"
        band=$((band + 1))
      fi
    done
    remote "$region" "$commands"
  done
  touch "$STATE/latency"
  check
}

off() {
  local region
  for region in eu us ap; do
    remote "$region" "tc qdisc del dev wg0 root 2>/dev/null || true"
  done
  rm -f "$STATE/latency"
  check
}

check() {
  local region peer
  for region in eu us ap; do
    for peer in eu us ap; do
      if [[ "$peer" > "$region" ]]; then
        echo "$region -> $peer round trip: $(remote "$region" "ping -c 3 -q $(wg_ip "$peer") | tail -1 | cut -d/ -f5") ms"
      fi
    done
  done
}

case "${1:-}" in
  on) on ;;
  off) off ;;
  check) check ;;
  *) echo "Usage: deploy/local/latency.sh {on|off|check}" >&2; exit 1 ;;
esac
