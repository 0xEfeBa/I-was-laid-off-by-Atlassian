LIMA_CPUS=${LIMA_CPUS:-2}
LIMA_MEMORY=${LIMA_MEMORY:-3.5}

lima_name() {
  echo "$PROJECT-$1"
}

lima_ip() {
  limactl shell "$(lima_name "$1")" -- ip -4 -o addr show dev lima0 | awk '{print $4}' | cut -d/ -f1
}

lima_exists() {
  limactl list -q 2>/dev/null | grep -qx "$(lima_name "$1")"
}

provider_check() {
  if ! command -v limactl >/dev/null; then
    echo "limactl is needed (brew install lima)" >&2
    exit 1
  fi
}

provider_create() {
  sed "s|@KEY@|$(cat "$STATE/id_ed25519.pub")|g" "$ROOT/deploy/local/lima.yaml" > "$STATE/lima.yaml"
  local region
  for region in $NODES; do
    if lima_exists "$region"; then
      limactl start --tty=false "$(lima_name "$region")" >"$STATE/lima-$region.log" 2>&1 || true
    else
      echo "Creating $(lima_name "$region") ($LIMA_CPUS CPU, $LIMA_MEMORY GiB)"
      limactl start --tty=false --name="$(lima_name "$region")" --cpus="$LIMA_CPUS" --memory="$LIMA_MEMORY" \
        "$STATE/lima.yaml" >"$STATE/lima-$region.log" 2>&1 \
        || { echo "Could not start $(lima_name "$region"); see $STATE/lima-$region.log" >&2; exit 1; }
    fi
    lima_ip "$region" > "$STATE/ip-$region"
    echo "$region is at $(public_ip "$region")"
  done
}

provider_poweroff_command() {
  echo "limactl stop --force $(lima_name "$1")"
}

provider_poweron() {
  local region=$1 before
  before=$(public_ip "$region")
  limactl start --tty=false "$(lima_name "$region")" >"$STATE/lima-$region.log" 2>&1
  ssh-keygen -q -R "$before" -f "$STATE/known_hosts" >/dev/null 2>&1 || true
  lima_ip "$region" > "$STATE/ip-$region"
  if [[ "$(public_ip "$region")" != "$before" ]]; then
    echo "$region came back at $(public_ip "$region") instead of $before; the WireGuard mesh will be rebuilt"
    touch "$STATE/mesh-stale"
  fi
}

provider_settle() {
  if [[ -f "$STATE/mesh-stale" ]]; then
    setup_wireguard
    rm -f "$STATE/mesh-stale"
  fi
  if [[ -f "$STATE/latency" ]]; then
    "$ROOT/deploy/local/latency.sh" on
  fi
}

provider_list() {
  limactl list 2>/dev/null | awk -v p="$PROJECT-" 'NR == 1 || index($1, p) == 1'
}

provider_delete() {
  local region
  for region in $NODES; do
    if lima_exists "$region"; then
      limactl delete --force "$(lima_name "$region")" >/dev/null 2>&1
    fi
  done
}
