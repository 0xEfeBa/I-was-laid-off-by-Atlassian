#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
ROOT=$(cd ../.. && pwd)

PROVIDER=${PROVIDER:-hcloud}
STATE=${STATE:-.state}
if [[ "$STATE" != /* ]]; then
  STATE="$PWD/$STATE"
fi
OBSERVABILITY=${OBSERVABILITY:-yes}
PROJECT=tri-edge
REGIONS="eu us ap"
if [[ "$OBSERVABILITY" == yes ]]; then
  NODES="$REGIONS obs"
else
  NODES="$REGIONS"
fi
REMOTE_DIR=/opt/tri-edge
TENANT_SOURCE=10.99.0.1
SAMPLE_BACKEND=127.0.0.1:8180
IMAGES=${IMAGES:-ghcr.io/0xefeba/tri-edge}
VERSION=${VERSION:-}
RELEASE_WORKFLOW=https://github.com/0xEfeBa/I-was-laid-off-by-Atlassian/.github/workflows/release.yml@refs/heads/main
APP_SERVICES="control-plane control-plane-2 identity identity-2 broker broker-2 edge-sidecar edge-sidecar-2 echo"
SSH_OPTS=(-i "$STATE/id_ed25519" -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile="$STATE/known_hosts"
  -o ConnectTimeout=10 -o ServerAliveInterval=15 -o LogLevel=ERROR)

location() {
  case $1 in eu) echo nbg1 ;; us) echo ash ;; ap) echo sin ;; obs) echo nbg1 ;; esac
}

wg_ip() {
  case $1 in eu) echo 10.66.0.1 ;; us) echo 10.66.0.2 ;; ap) echo 10.66.0.3 ;; obs) echo 10.66.0.4 ;; esac
}

pg_port() {
  case $1 in eu) echo 5431 ;; us) echo 5432 ;; ap) echo 5433 ;; esac
}

tunnel_port() {
  case $1 in eu) echo 15431 ;; us) echo 25431 ;; ap) echo 35431 ;; esac
}

provider_check() {
  if [[ -z "${HCLOUD_TOKEN:-}" ]] && [[ -z "$(hcloud context active 2>/dev/null)" ]]; then
    echo "Set HCLOUD_TOKEN or run 'hcloud context create <name>' with a Hetzner Cloud API token first" >&2
    exit 1
  fi
}

provider_create() {
  hcloud ssh-key describe "$PROJECT" >/dev/null 2>&1 \
    || hcloud ssh-key create --name "$PROJECT" --public-key-from-file "$STATE/id_ed25519.pub" --label project="$PROJECT" >/dev/null
  hcloud firewall describe "$PROJECT" >/dev/null 2>&1 \
    || hcloud firewall create --name "$PROJECT" --label project="$PROJECT" >/dev/null
  create_servers
  firewall_rules > "$STATE/firewall.json"
  hcloud firewall replace-rules "$PROJECT" --rules-file "$STATE/firewall.json" >/dev/null
}

provider_poweroff_command() {
  echo "hcloud server poweroff $PROJECT-$1"
}

provider_poweron() {
  hcloud server poweron "$PROJECT-$1" >/dev/null
}

provider_list() {
  hcloud server list -l project="$PROJECT"
}

provider_delete() {
  for region in $NODES; do
    hcloud server delete "$PROJECT-$region" >/dev/null 2>&1 &
  done
  wait
  hcloud firewall delete "$PROJECT" >/dev/null 2>&1 || true
  hcloud ssh-key delete "$PROJECT" >/dev/null 2>&1 || true
}

others_than() {
  local node
  for node in $NODES; do
    if [[ "$node" != "$1" ]]; then
      echo "$node"
    fi
  done
}

public_ip() {
  cat "$STATE/ip-$1"
}

secret() {
  cat "$STATE/secret-$1"
}

remote() {
  local region=$1
  shift
  ssh "${SSH_OPTS[@]}" "root@$(public_ip "$region")" "$@"
}

dc() {
  local region=$1
  shift
  remote "$region" "cd $REMOTE_DIR && docker compose --project-directory . -f deploy/hetzner/region.compose.yaml --env-file region.env $*"
}

psql_on() {
  local cluster=$1 database=$2
  dc "$cluster" "exec -T -e PGPASSWORD=$(secret postgres) db-$cluster psql -h 127.0.0.1 -p $(pg_port "$cluster") -U postgres -d $database -v ON_ERROR_STOP=1 -tA"
}

each() {
  each_of "$REGIONS" "$@"
}

each_of() {
  local nodes=$1 pids=() region
  shift
  for region in $nodes; do
    "$@" "$region" &
    pids+=($!)
  done
  for pid in "${pids[@]}"; do
    wait "$pid"
  done
}

server_type() {
  hcloud server-type list -o json | python3 -c '
import json, sys
wanted = set(sys.argv[1:])
best = None
for t in json.load(sys.stdin):
    if t.get("deprecation") or t.get("architecture") != "x86" or t["cores"] < 2 or t["memory"] < 8:
        continue
    prices = {p["location"]: float(p["price_hourly"]["gross"]) for p in t["prices"]}
    retired = {l["name"] for l in t.get("locations", []) if l.get("deprecation")}
    if not wanted <= prices.keys() or wanted & retired:
        continue
    cost = max(prices[l] for l in wanted)
    if best is None or cost < best[0]:
        best = (cost, t["name"])
if best is None:
    sys.exit("No server type with 2+ cores and 8+ GB is sold in all of " + ", ".join(sorted(wanted)))
print(best[1])
' "$@"
}

firewall_rules() {
  python3 - "${EDGE_CLIENTS:-}" "$(public_ip eu)" "$(public_ip us)" "$(public_ip ap)" "$(public_ip obs)" <<'PY'
import json, sys
clients = [c for c in sys.argv[1].split(",") if c]
servers = [ip + "/32" for ip in sys.argv[2:]]
anywhere = ["0.0.0.0/0", "::/0"]
rules = [
    {"direction": "in", "protocol": "tcp", "port": "22", "source_ips": anywhere},
    {"direction": "in", "protocol": "udp", "port": "51820", "source_ips": servers},
    {"direction": "in", "protocol": "icmp", "source_ips": servers},
]
if clients:
    rules.append({"direction": "in", "protocol": "tcp", "port": "8080", "source_ips": clients})
print(json.dumps(rules))
PY
}

open_edge() {
  if [[ "$PROVIDER" != hcloud ]]; then
    return
  fi
  local clients=${EDGE_CLIENTS:-}
  if [[ -z "$clients" ]]; then
    clients="$(remote eu 'echo ${SSH_CLIENT%% *}')/32"
  fi
  EDGE_CLIENTS=$clients firewall_rules > "$STATE/firewall.json"
  hcloud firewall replace-rules "$PROJECT" --rules-file "$STATE/firewall.json" >/dev/null
  echo "The edge (8080) is open only to $clients"
}

setup_keeper() {
  local region=$1
  remote "$region" "cat > /usr/local/sbin/triedge-keeper && chmod 755 /usr/local/sbin/triedge-keeper" <<'EOF'
#!/bin/sh
now=$(date +%s)
for id in $(docker ps -aq --filter label=com.docker.compose.project --filter status=exited); do
  docker inspect -f '{{.HostConfig.RestartPolicy.Name}} {{.State.ExitCode}} {{.State.FinishedAt}} {{.Name}} {{json .State.Error}}' "$id"
done | while read -r policy code finished name error; do
  case "$policy" in unless-stopped|always) ;; *) continue ;; esac
  case "$code" in 0|137|143) [ "$error" = '""' ] && continue ;; esac
  [ $(( now - $(date -d "$finished" +%s) )) -ge 30 ] || continue
  logger -t triedge-keeper "starting $name, which exited with $code: $error"
  docker start "${name#/}" >/dev/null
done
EOF
  remote "$region" "cat > /etc/systemd/system/triedge-keeper.service" <<'EOF'
[Unit]
Description=Start services that stopped on their own and that Docker gave up restarting
After=docker.service

[Service]
Type=oneshot
ExecStart=/usr/local/sbin/triedge-keeper
EOF
  remote "$region" "cat > /etc/systemd/system/triedge-keeper.timer" <<'EOF'
[Unit]
Description=Check every 30 s for services that need starting

[Timer]
OnBootSec=60s
OnUnitActiveSec=30s
AccuracySec=5s

[Install]
WantedBy=timers.target
EOF
  remote "$region" "systemctl daemon-reload && systemctl enable --now triedge-keeper.timer >/dev/null 2>&1"
  echo "Keeper is watching the services in $region"
}

new_secret() {
  test -f "$STATE/secret-$1" || (umask 077 && openssl rand -hex 16 > "$STATE/secret-$1")
}

signing_jwk() {
  openssl ecparam -name prime256v1 -genkey -noout 2>/dev/null | openssl ec -text -noout 2>/dev/null | python3 -c '
import base64, json, re, secrets, sys
text = sys.stdin.read()
def block(name, end):
    part = text.split(name + ":", 1)[1].split(end, 1)[0]
    return bytes.fromhex(re.sub(r"[^0-9a-f]", "", part))
b64 = lambda raw: base64.urlsafe_b64encode(raw).rstrip(b"=").decode()
d = block("priv", "pub")[-32:].rjust(32, b"\0")
pub = block("pub", "ASN1 OID")
print(json.dumps({"kty": "EC", "crv": "P-256", "use": "sig", "alg": "ES256", "kid": secrets.token_hex(8),
                  "x": b64(pub[1:33]), "y": b64(pub[33:65]), "d": b64(d)}))
'
}

prepare_state() {
  mkdir -p "$STATE"
  chmod 700 "$STATE"
  test -f "$STATE/id_ed25519" || ssh-keygen -q -t ed25519 -N "" -C "$PROJECT" -f "$STATE/id_ed25519"
  for name in postgres replication patroni_api monitoring identity edge_sidecar broker control_plane \
    etcd_root etcd_patroni etcd_identity etcd_edge_sidecar etcd_broker etcd_control_plane; do
    new_secret "$name"
  done
  test -f "$STATE/signing.jwk" || (umask 077 && signing_jwk > "$STATE/signing.jwk")
}

create_servers() {
  local type obs_type
  type=$(server_type "$(location eu)" "$(location us)" "$(location ap)")
  obs_type=${OBS_TYPE:-$(server_type "$(location obs)")}
  echo "Creating three $type servers and one $obs_type server for observability"
  for region in $NODES; do
    if ! hcloud server describe "$PROJECT-$region" >/dev/null 2>&1; then
      hcloud server create --name "$PROJECT-$region" --type "$([[ $region == obs ]] && echo "$obs_type" || echo "$type")" --image ubuntu-24.04 \
        --location "$(location "$region")" --ssh-key "$PROJECT" --firewall "$PROJECT" \
        --user-data-from-file cloud-init.yaml --label project="$PROJECT" --label region="$region" >/dev/null &
    fi
  done
  wait
  for region in $NODES; do
    hcloud server ip "$PROJECT-$region" > "$STATE/ip-$region"
  done
}

wait_for_server() {
  local region=$1
  for _ in $(seq 1 60); do
    if remote "$region" true 2>/dev/null; then
      break
    fi
    sleep 5
  done
  remote "$region" "cloud-init status --wait >/dev/null || test \$? -eq 2"
  echo "$region is up ($(public_ip "$region"))"
}

setup_wireguard() {
  for region in $NODES; do
    remote "$region" "umask 077; test -f /etc/wireguard/private.key || wg genkey > /etc/wireguard/private.key; wg pubkey < /etc/wireguard/private.key" \
      > "$STATE/wg-$region.pub"
  done
  for region in $NODES; do
    {
      printf '[Interface]\nAddress = %s/24\nListenPort = 51820\nPostUp = wg set %%i private-key /etc/wireguard/private.key\n\n' "$(wg_ip "$region")"
      for peer in $NODES; do
        if [[ "$peer" != "$region" ]]; then
          printf '[Peer]\nPublicKey = %s\nEndpoint = %s:51820\nAllowedIPs = %s/32\nPersistentKeepalive = 25\n\n' \
            "$(cat "$STATE/wg-$peer.pub")" "$(public_ip "$peer")" "$(wg_ip "$peer")"
        fi
      done
    } | remote "$region" "umask 077; cat > /etc/wireguard/wg0.conf && systemctl enable wg-quick@wg0 >/dev/null 2>&1 && systemctl restart wg-quick@wg0"
  done
  for peer in $(others_than eu); do
    remote eu "ping -c 1 -W 5 $(wg_ip "$peer") >/dev/null" || { echo "WireGuard tunnel to $peer is not up" >&2; exit 1; }
  done
  echo "WireGuard mesh is up"
}

setup_tenant_egress() {
  local region=$1
  remote "$region" "mkdir -p /etc/triedge && umask 077 && cat > /etc/triedge/tenant-egress.env" <<EOF
TENANT_SOURCE=$TENANT_SOURCE
TENANT_ALLOW=$SAMPLE_BACKEND
SERVER_IPS=$(for node in $NODES; do public_ip "$node"; done | xargs)
EOF
  remote "$region" "cat > /usr/local/sbin/triedge-tenant-egress && chmod 755 /usr/local/sbin/triedge-tenant-egress" < tenant-egress.sh
  remote "$region" "cat > /etc/systemd/system/triedge-tenant-egress.service" < tenant-egress.service
  remote "$region" "systemctl daemon-reload && systemctl enable triedge-tenant-egress >/dev/null 2>&1 && systemctl restart triedge-tenant-egress"
  echo "Tenant egress rules are set in $region"
}

bundle() {
  local jars=()
  if [[ -z "$VERSION" ]]; then
    (cd "$ROOT" && ./gradlew --quiet :services:identity:bootJar :services:edge-sidecar:bootJar \
      :services:broker:bootJar :services:control-plane:bootJar :services:echo:bootJar)
    jars=(services/identity/build/libs/app.jar services/edge-sidecar/build/libs/app.jar \
      services/broker/build/libs/app.jar services/control-plane/build/libs/app.jar services/echo/build/libs/app.jar)
  fi
  COPYFILE_DISABLE=1 tar -czf "$STATE/bundle.tgz" -C "$ROOT" docker db deploy/system-tenants envoy/bootstrap.yaml \
    deploy/etcd-auth.sh deploy/hetzner/patroni.Dockerfile deploy/hetzner/patroni.yml \
    deploy/hetzner/region.compose.yaml deploy/hetzner/obs.compose.yaml deploy/hetzner/prometheus.yml observability \
    ${jars[@]+"${jars[@]}"}
}

distribute() {
  echo "Uploading $(du -h "$STATE/bundle.tgz" | cut -f1) to eu"
  scp -q "${SSH_OPTS[@]}" "$STATE/bundle.tgz" "root@$(public_ip eu):/opt/bundle.tgz"
  remote eu "(timeout 600 python3 -m http.server 8099 --bind $(wg_ip eu) --directory /opt >/dev/null 2>&1 &)"
  sleep 2
  for region in $(others_than eu); do
    remote "$region" "curl -fsS -o /opt/bundle.tgz http://$(wg_ip eu):8099/bundle.tgz" &
  done
  wait
  remote eu "pkill -f 'http[.]server 8099' || true"
  for region in $NODES; do
    remote "$region" "rm -rf $REMOTE_DIR && mkdir -p $REMOTE_DIR && tar -xzf /opt/bundle.tgz -C $REMOTE_DIR"
  done
}

write_env() {
  local region=$1
  {
    echo "REGION=$region"
    echo "SELF=$(wg_ip "$region")"
    echo "EU_IP=$(wg_ip eu)"
    echo "US_IP=$(wg_ip us)"
    echo "AP_IP=$(wg_ip ap)"
    echo "OBS_IP=$(wg_ip obs)"
    echo "POSTGRES_PASSWORD=$(secret postgres)"
    echo "REPLICATION_PASSWORD=$(secret replication)"
    echo "PATRONI_API_PASSWORD=$(secret patroni_api)"
    echo "MONITORING_DB_PASSWORD=$(secret monitoring)"
    echo "TENANT_SOURCE=$TENANT_SOURCE"
    echo "IDENTITY_DB_PASSWORD=$(secret identity)"
    echo "EDGE_SIDECAR_DB_PASSWORD=$(secret edge_sidecar)"
    echo "BROKER_DB_PASSWORD=$(secret broker)"
    echo "CONTROL_PLANE_DB_PASSWORD=$(secret control_plane)"
    echo "IDENTITY_SIGNING_JWK=$(cat "$STATE/signing.jwk")"
    echo "ETCD_PATRONI_PASSWORD=$(secret etcd_patroni)"
    echo "ETCD_IDENTITY_PASSWORD=$(secret etcd_identity)"
    echo "ETCD_EDGE_SIDECAR_PASSWORD=$(secret etcd_edge_sidecar)"
    echo "ETCD_BROKER_PASSWORD=$(secret etcd_broker)"
    echo "ETCD_CONTROL_PLANE_PASSWORD=$(secret etcd_control_plane)"
    echo "IMAGES=$IMAGES"
    echo "VERSION=${VERSION:-local}"
  } | remote "$region" "umask 077; cat > $REMOTE_DIR/region.env"
}

build_images() {
  if [[ -n "$VERSION" ]]; then
    dc "$1" "pull --quiet"
    echo "Images $VERSION pulled in $1"
  else
    dc "$1" "build --quiet db-eu identity edge-sidecar broker control-plane echo"
    echo "Images built in $1"
  fi
}

migrations_image() {
  if [[ -n "$VERSION" ]]; then
    echo "$IMAGES-migrations:$VERSION"
  else
    echo tri-edge-flyway
  fi
}

start_etcd() {
  dc "$1" "up -d etcd" >/dev/null 2>&1
}

wait_for_etcd() {
  for _ in $(seq 1 60); do
    if dc eu "exec -T etcd etcdctl endpoint health --cluster" >/dev/null 2>&1; then
      echo "etcd cluster is healthy"
      return
    fi
    sleep 2
  done
  echo "etcd cluster did not become healthy" >&2
  exit 1
}

enable_etcd_auth() {
  {
    echo "ETCD_ROOT_PASSWORD=$(secret etcd_root)"
    echo "ETCD_PATRONI_PASSWORD=$(secret etcd_patroni)"
    echo "ETCD_IDENTITY_PASSWORD=$(secret etcd_identity)"
    echo "ETCD_EDGE_SIDECAR_PASSWORD=$(secret etcd_edge_sidecar)"
    echo "ETCD_BROKER_PASSWORD=$(secret etcd_broker)"
    echo "ETCD_CONTROL_PLANE_PASSWORD=$(secret etcd_control_plane)"
  } | remote eu "umask 077; cat > /tmp/etcd-auth.env"
  remote eu "cd $REMOTE_DIR && set -a && . /tmp/etcd-auth.env && set +a && rm -f /tmp/etcd-auth.env \
    && ETCDCTL='docker compose --project-directory . -f deploy/hetzner/region.compose.yaml --env-file region.env exec -T -e ETCDCTL_USER etcd etcdctl' \
    sh deploy/etcd-auth.sh"
}

start_home_database() {
  local region=$1
  dc "$region" "up -d db-$region" >/dev/null 2>&1
  for _ in $(seq 1 90); do
    if remote "$region" "curl -fs -o /dev/null http://$(wg_ip "$region"):$(rest_port "$region")/primary"; then
      echo "Cluster $region has its leader in $region"
      return
    fi
    sleep 2
  done
  echo "Cluster $region did not elect a leader" >&2
  exit 1
}

rest_port() {
  case $1 in eu) echo 8008 ;; us) echo 8009 ;; ap) echo 8010 ;; esac
}

start_replicas() {
  local region=$1 cluster
  for cluster in $REGIONS; do
    if [[ "$cluster" != "$region" ]]; then
      dc "$region" "up -d db-$cluster" >/dev/null 2>&1
    fi
  done
}

wait_for_replicas() {
  local cluster=$1
  for _ in $(seq 1 120); do
    if [[ "$(remote "$cluster" "curl -fs http://$(wg_ip "$cluster"):$(rest_port "$cluster")/cluster" | python3 -c '
import json, sys
members = json.load(sys.stdin)["members"]
print(sum(1 for m in members if m["role"] != "leader" and m["state"] == "streaming"))
' 2>/dev/null)" == "2" ]]; then
      echo "Cluster $cluster has two streaming replicas"
      return
    fi
    sleep 3
  done
  echo "Cluster $cluster replicas are not streaming" >&2
  exit 1
}

migrate() {
  local cluster=$1 port
  port=$(pg_port "$cluster")
  if [[ "$(psql_on "$cluster" postgres <<< "SELECT count(*) FROM pg_database WHERE datname = 'triedge'")" == "0" ]]; then
    psql_on "$cluster" postgres <<< "CREATE DATABASE triedge" >/dev/null
  fi
  if [[ -n "$VERSION" ]]; then
    remote "$cluster" "docker pull -q $(migrations_image) >/dev/null"
  else
    remote "$cluster" "docker build -q -t tri-edge-flyway $REMOTE_DIR/db >/dev/null"
  fi
  remote "$cluster" "docker run --rm --network host $(migrations_image) \
    -url='jdbc:postgresql://127.0.0.1:$port/triedge' -user=postgres -password=$(secret postgres) migrate" >/dev/null
  psql_on "$cluster" triedge >/dev/null <<SQL
ALTER ROLE identity_service PASSWORD '$(secret identity)';
ALTER ROLE edge_sidecar PASSWORD '$(secret edge_sidecar)';
ALTER ROLE broker PASSWORD '$(secret broker)';
ALTER ROLE control_plane PASSWORD '$(secret control_plane)';
ALTER ROLE monitoring PASSWORD '$(secret monitoring)';
SQL
  echo "Cluster $cluster is migrated"
}

start_apps() {
  local services="identity identity-2 edge-sidecar edge-sidecar-2 broker broker-2 control-plane control-plane-2 echo envoy"
  if [[ "$OBSERVABILITY" == yes ]]; then
    services="$services alloy postgres-exporter-eu postgres-exporter-us postgres-exporter-ap"
  fi
  dc "$1" "up -d $services" >/dev/null 2>&1
}

start_observability() {
  if [[ "$OBSERVABILITY" != yes ]]; then
    echo "Observability is turned off"
    return
  fi
  remote obs "cd $REMOTE_DIR && SELF=$(wg_ip obs) docker compose --project-directory . -f deploy/hetzner/obs.compose.yaml up -d" >/dev/null 2>&1
  for _ in $(seq 1 60); do
    if remote obs "curl -fs -o /dev/null http://127.0.0.1:3000/api/health"; then
      echo "Observability is up; open it with deploy/hetzner/regions.sh grafana"
      return
    fi
    sleep 3
  done
  echo "Observability did not come up; see deploy/hetzner/regions.sh logs obs" >&2
  exit 1
}

grafana() {
  echo "Grafana: http://localhost:3000 (Ctrl+C closes the tunnel)"
  ssh "${SSH_OPTS[@]}" -N -L 3000:127.0.0.1:3000 "root@$(public_ip obs)"
}

wait_for_gateway() {
  local region=$1
  for _ in $(seq 1 90); do
    if curl -fs -o /dev/null -H "Host: localhost" "http://$(public_ip "$region"):8080/.well-known/jwks.json"; then
      echo "Gateway in $region: http://$(public_ip "$region"):8080"
      return
    fi
    sleep 3
  done
  echo "Gateway in $region did not come up; see: deploy/hetzner/regions.sh logs $region" >&2
  exit 1
}

up() {
  provider_check
  prepare_state
  provider_create
  bundle
  each_of "$NODES" wait_for_server
  open_edge
  setup_wireguard
  each setup_tenant_egress
  distribute
  start_observability
  each write_env
  each build_images
  each start_etcd
  wait_for_etcd
  enable_etcd_auth
  each start_home_database
  each start_replicas
  each wait_for_replicas
  for cluster in $REGIONS; do
    migrate "$cluster"
  done
  each start_apps
  each wait_for_gateway
  each setup_keeper
  echo "Ready. Next: deploy/hetzner/regions.sh measure, then test-db or test"
}

measure() {
  provider_check
  for peer in us ap; do
    echo "eu -> $peer round trip: $(remote eu "ping -c 5 -q $(wg_ip "$peer") | tail -1 | cut -d/ -f5") ms"
  done
  psql_on eu postgres <<< "CREATE TABLE IF NOT EXISTS bench (id bigint PRIMARY KEY)" >/dev/null
  dc eu "exec -T db-eu sh -c 'cat > /tmp/insert.sql'" <<'SQL'
\set id random(1, 9000000000000000)
INSERT INTO bench VALUES (:id) ON CONFLICT DO NOTHING;
SQL
  printf '\n| %-30s | %-7s | %-12s | %-10s |\n' "commit waits for" "clients" "latency" "commits/s"
  printf '| %-30s | %-7s | %-12s | %-10s |\n' "------------------------------" "-------" "------------" "----------"
  for mode in local on; do
    for clients in 1 16; do
      local out label
      out=$(dc eu "exec -T -e PGPASSWORD=$(secret postgres) -e PGOPTIONS='-c synchronous_commit=$mode' db-eu pgbench -n -h 127.0.0.1 -p 5431 -U postgres -c $clients -j $clients -T 20 -f /tmp/insert.sql postgres")
      label=$([[ $mode == local ]] && echo "eu only" || echo "eu + one other continent")
      printf '| %-30s | %-7s | %-12s | %-10s |\n' "$label" "$clients" \
        "$(grep 'latency average' <<< "$out" | awk '{print $4 " ms"}')" \
        "$(grep '^tps' <<< "$out" | awk '{printf "%.0f", $3}')"
    done
  done
}

close_tunnels() {
  for region in $REGIONS; do
    ssh "${SSH_OPTS[@]}" -S "$STATE/tunnel-$region" -O exit "root@$(public_ip "$region")" >/dev/null 2>&1 || true
  done
}

region_arg() {
  local region=${1:-eu}
  if [[ " $REGIONS " != *" $region "* ]]; then
    echo "Unknown region '$region'; use one of: $REGIONS" >&2
    exit 1
  fi
  echo "$region"
}

test_db() {
  provider_check
  local lost
  lost=$(region_arg "${1:-}")
  psql_on "$lost" postgres <<< "CREATE TABLE IF NOT EXISTS writes (id bigint PRIMARY KEY); TRUNCATE writes;" >/dev/null
  trap close_tunnels EXIT
  for region in $REGIONS; do
    ssh "${SSH_OPTS[@]}" -f -N -M -S "$STATE/tunnel-$region" -o ExitOnForwardFailure=yes \
      -L "$(tunnel_port "$region"):127.0.0.1:$(pg_port "$lost")" "root@$(public_ip "$region")"
  done
  (cd "$ROOT" && ./gradlew :tests:region-loss:test --tests '*RemoteRegionLossIT' --rerun \
    -Ptriedge.remote.eu="127.0.0.1:$(tunnel_port eu)" \
    -Ptriedge.remote.us="127.0.0.1:$(tunnel_port us)" \
    -Ptriedge.remote.ap="127.0.0.1:$(tunnel_port ap)" \
    -Ptriedge.remote.password="$(secret postgres)" \
    -Ptriedge.remote.lose="$lost" \
    -Ptriedge.remote.kill="$(provider_poweroff_command "$lost")")
  echo "$lost is powered off. Run deploy/hetzner/regions.sh heal $lost to bring it back."
}

test_apps() {
  provider_check
  local lost
  lost=$(region_arg "${1:-}")
  (cd "$ROOT/tests/e2e" && EU_URL="http://$(public_ip eu):8080" US_URL="http://$(public_ip us):8080" \
    AP_URL="http://$(public_ip ap):8080" LOSE="$lost" KILL_COMMAND="$(provider_poweroff_command "$lost")" \
    pnpm exec playwright test -c playwright.regions.config.ts)
  echo "$lost is powered off. Run deploy/hetzner/regions.sh heal $lost to bring it back."
}

any_up() {
  local region
  for region in $REGIONS; do
    if remote "$region" true 2>/dev/null; then
      echo "$region"
      return
    fi
  done
  echo "No region answers over SSH" >&2
  exit 1
}

member_state() {
  local observer=$1 cluster=$2 member=$3
  dc "$observer" "exec -T db-$cluster /opt/patroni/bin/patronictl -c /etc/patroni.yml list -f json" 2>/dev/null \
    | python3 -c '
import json, sys
try:
    members = json.load(sys.stdin)
except ValueError:
    members = []
print(next((m["Role"] + "/" + m["State"] for m in members if m["Member"] == sys.argv[1]), ""))' "$member" || true
}

switch_home() {
  local observer=$1 cluster=$2 deadline state answer=""
  deadline=$(( $(date +%s) + 120 ))
  while (( $(date +%s) < deadline )); do
    state=$(member_state "$observer" "$cluster" "$cluster-$cluster")
    if [[ "$state" == Leader/running ]]; then
      return
    fi
    if [[ "$state" =~ ^(Quorum|Sync)\ Standby/streaming$ ]]; then
      answer=$(dc "$observer" "exec -T db-$cluster /opt/patroni/bin/patronictl -c /etc/patroni.yml switchover $cluster --candidate $cluster-$cluster --force" 2>&1)
      echo "$answer" | grep -iE "error|fail|not|switched over|scheduled" | sed "s/^/patroni ($cluster): /"
      for _ in $(seq 1 15); do
        state=$(member_state "$observer" "$cluster" "$cluster-$cluster")
        if [[ "$state" == Leader/running ]]; then
          return
        fi
        sleep 2
      done
    fi
    sleep 5
  done
  echo "The switchover of cluster $cluster back to $cluster-$cluster did not finish in 120 s: $state" >&2
  echo "Last answer from Patroni: ${answer:-none, $cluster-$cluster never joined the quorum}" >&2
  exit 1
}

restore_home_leaders() {
  local observer cluster state
  observer=$(any_up)
  for cluster in $REGIONS; do
    state=""
    for _ in $(seq 1 60); do
      state=$(member_state "$observer" "$cluster" "$cluster-$cluster")
      if [[ "$state" =~ ^(Leader/running|.*/streaming)$ ]]; then
        break
      fi
      sleep 5
    done
    if [[ "$state" != Leader/running ]]; then
      if [[ "$state" != */streaming ]]; then
        echo "$cluster-$cluster is '$state' and cannot lead cluster $cluster again; see deploy/hetzner/regions.sh logs $cluster" >&2
        exit 1
      fi
      switch_home "$observer" "$cluster"
    fi
  done
  for cluster in $REGIONS; do
    wait_for_replicas "$cluster"
  done
}

provider_settle() {
  true
}

heal() {
  provider_check
  local regions=${*:-eu} region
  for region in $regions; do
    region_arg "$region" >/dev/null
  done
  for region in $regions; do
    provider_poweron "$region"
  done
  for region in $regions; do
    wait_for_server "$region"
  done
  provider_settle
  restore_home_leaders
  for region in $regions; do
    wait_for_gateway "$region"
  done
  status
}

status() {
  provider_check
  provider_list
  local region
  for region in us ap eu; do
    if remote "$region" true 2>/dev/null; then
      for cluster in $REGIONS; do
        dc "$region" "exec -T db-$cluster /opt/patroni/bin/patronictl -c /etc/patroni.yml list" 2>/dev/null | sed -n '1,7p'
      done
      return
    fi
  done
}

logs() {
  provider_check
  if [[ "${1:-}" == obs ]]; then
    remote obs "cd $REMOTE_DIR && SELF=$(wg_ip obs) docker compose --project-directory . -f deploy/hetzner/obs.compose.yaml logs --tail 100 ${2:-}"
    return
  fi
  dc "${1:-eu}" "logs --tail 100 ${2:-}"
}

management_port() {
  case $1 in control-plane) echo 9100 ;; control-plane-2) echo 9101 ;; broker) echo 9110 ;; broker-2) echo 9111 ;;
    edge-sidecar) echo 9120 ;; edge-sidecar-2) echo 9121 ;; identity) echo 9130 ;; identity-2) echo 9131 ;;
    echo) echo 9180 ;; esac
}

wait_healthy() {
  local region=$1 service=$2
  for _ in $(seq 1 60); do
    if remote "$region" "curl -fs -o /dev/null http://$(wg_ip "$region"):$(management_port "$service")/actuator/health"; then
      return
    fi
    sleep 2
  done
  echo "$service in $region did not become healthy; see: deploy/hetzner/regions.sh logs $region $service" >&2
  exit 1
}

verify_images() {
  if ! command -v cosign >/dev/null; then
    echo "cosign is needed to check the images (brew install cosign)" >&2
    exit 1
  fi
  local image
  for image in patroni migrations identity edge-sidecar broker control-plane echo; do
    cosign verify --certificate-identity "$RELEASE_WORKFLOW" \
      --certificate-oidc-issuer https://token.actions.githubusercontent.com \
      "$IMAGES-$image:$VERSION" >/dev/null
  done
  echo "Images $VERSION are signed by the release workflow"
}

deploy() {
  provider_check
  VERSION=${1:?Usage: deploy/hetzner/regions.sh deploy <commit sha>}
  verify_images
  for cluster in $REGIONS; do
    migrate "$cluster"
  done
  local region service
  for region in $REGIONS; do
    write_env "$region"
    dc "$region" "pull --quiet $APP_SERVICES"
    for service in $APP_SERVICES; do
      dc "$region" "up -d --no-deps $service" >/dev/null 2>&1
      wait_healthy "$region" "$service"
    done
    wait_for_gateway "$region"
    echo "$region runs $VERSION"
  done
}

load() {
  provider_check
  remote us "docker run --rm -i --network host -e GATEWAY_URL=http://127.0.0.1:8080 -e RATE=${RATE:-50} \
    -e DURATION=${DURATION:-1m} grafana/k6:1.3.0 run -" < "$ROOT/tests/load/gateway.js"
}

exposed() {
  provider_check
  local region open found=0
  for region in $NODES; do
    open=$(remote "$region" "ss -Htlnup" | grep -v '"systemd-timesyn"' | awk '{print $1 " " $5}' \
      | grep -Ev '^udp .*%[a-z0-9]+:68$' \
      | grep -Ev ' (\[::1\]|(\[::ffff:)?(127\.[0-9.]+|10\.66\.0\.[0-9]+|10\.99\.0\.1)(%[a-z0-9]+)?\]?):[0-9]+$' \
      | grep -Ev '^tcp .*:(22|8080|9902)$|^udp .*:51820$' || true)
    if [[ -n "$open" ]]; then
      found=1
      echo "$region listens on public addresses:"
      sed 's/^/  /' <<< "$open"
    fi
  done
  if [[ $found == 1 ]]; then
    exit 1
  fi
  echo "Only SSH, the edge (8080), Envoy metrics (9902) and WireGuard listen on public addresses"
}

down() {
  provider_check
  provider_delete
  rm -rf "$STATE"
  provider_list
}

if [[ "$PROVIDER" != hcloud ]]; then
  source "$ROOT/deploy/local/$PROVIDER.sh"
fi

if [[ "${REGIONS_LIBRARY:-no}" == yes ]]; then
  return 0
fi

case "${1:-}" in
  up) up ;;
  measure) measure ;;
  test-db) shift; test_db "$@" ;;
  test) shift; test_apps "$@" ;;
  heal) shift; heal "$@" ;;
  status) status ;;
  logs) shift; logs "$@" ;;
  grafana) grafana ;;
  exposed) exposed ;;
  open-edge) provider_check; open_edge ;;
  load) load ;;
  deploy) shift; deploy "$@" ;;
  down) down ;;
  *) echo "Usage: deploy/hetzner/regions.sh {up|deploy <commit sha>|measure|test-db [region]|test [region]|heal [region...]|status|logs [region] [service]|grafana|exposed|open-edge|load|down}" >&2; exit 1 ;;
esac
