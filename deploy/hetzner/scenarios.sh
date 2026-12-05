#!/usr/bin/env bash
set -euo pipefail

REGIONS_LIBRARY=yes
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/regions.sh"

HTTP=(python3 "$ROOT/deploy/hetzner/scenario_http.py")
K6_IMAGE=grafana/k6:1.3.0
VERDICTS=()

gateway() {
  echo "http://$(public_ip "$1"):8080"
}

pass() {
  echo "PASS  $*"
  VERDICTS+=("PASS  $*")
}

fail() {
  echo "FAIL  $*"
  VERDICTS+=("FAIL  $*")
}

verdict() {
  local name=$1 failed=0 line
  echo
  echo "$name summary"
  for line in ${VERDICTS[@]+"${VERDICTS[@]}"}; do
    echo "  $line"
    if [[ "$line" == FAIL* ]]; then
      failed=1
    fi
  done
  return $failed
}

others() {
  local region
  for region in $REGIONS; do
    if [[ "$region" != "$1" ]]; then
      echo "$region"
    fi
  done
}

sql() {
  psql_on "$1" triedge <<< "$2"
}

leader_of() {
  local observer=$1 cluster=$2
  dc "$observer" "exec -T db-$cluster /opt/patroni/bin/patronictl -c /etc/patroni.yml list -f json" 2>/dev/null \
    | python3 -c '
import json, sys
try:
    members = json.load(sys.stdin)
except ValueError:
    members = []
print(next((m["Member"] for m in members if m["Role"] == "Leader" and m["State"] == "running"), ""))' || true
}

leader_count() {
  local observer=$1 cluster=$2
  dc "$observer" "exec -T db-$cluster /opt/patroni/bin/patronictl -c /etc/patroni.yml list -f json" 2>/dev/null \
    | python3 -c 'import json, sys; print(sum(1 for m in json.load(sys.stdin) if m["Role"] == "Leader"))'
}

member_psql() {
  local host=$1 cluster=$2 statement=$3 seconds=${4:-10}
  dc "$host" "exec -T -e PGPASSWORD=$(secret postgres) db-$cluster timeout $seconds psql -h 127.0.0.1 -p $(pg_port "$cluster") -U postgres -d triedge -v ON_ERROR_STOP=1 -tA -c \"$statement\"" 2>&1
}

acknowledged() {
  local host=$1 cluster=$2 table=$3 id=$4 seconds=${5:-10} out
  if out=$(member_psql "$host" "$cluster" "INSERT INTO $table VALUES ($id${6:+, '$6'}) RETURNING id" "$seconds"); then
    if [[ "$(head -1 <<< "$out" | tr -d '[:space:]')" == "$id" ]] && ! grep -q -i -E 'warning|canceling' <<< "$out"; then
      return 0
    fi
  fi
  return 1
}

healthy_start() {
  restore_home_leaders >/dev/null
  local region
  for region in $REGIONS; do
    wait_for_gateway "$region" >/dev/null
  done
}

k6_start() {
  local region=$1 name=$2
  shift 2
  remote "$region" "mkdir -p /tmp/k6 && rm -f /tmp/k6/$name.json && docker rm -f k6-$name >/dev/null 2>&1; true"
  remote "$region" "docker run --rm -i --name k6-$name -u 0 --network host -v /tmp/k6:/out $* $K6_IMAGE run --quiet --out json=/out/$name.json -" \
    < "$ROOT/tests/load/gateway.js" > "$STATE/k6-$name.log" 2>&1 &
  K6_PID=$!
}

k6_timeline() {
  local region=$1 name=$2
  shift 2
  remote "$region" "cat /tmp/k6/$name.json" > "$STATE/k6-$name.json"
  "${HTTP[@]}" timeline "$STATE/k6-$name.json" "$@"
}

partition() {
  provider_check
  local isolated observer peer cut="" restore="" started leader host moved="" acked=0 tried=0 survived user
  isolated=$(region_arg "${1:-}")
  observer=$(others "$isolated" | head -1)
  healthy_start
  echo "Isolating $isolated from the other regions while it keeps running"
  sql "$isolated" "CREATE TABLE IF NOT EXISTS partition_writes (id bigint PRIMARY KEY, side text NOT NULL); TRUNCATE partition_writes;" >/dev/null
  user=$("${HTTP[@]}" user "$(gateway "$isolated")" "split")
  for peer in $(others "$isolated"); do
    cut+="iptables -I INPUT -i wg0 -s $(wg_ip "$peer") -j DROP; iptables -I OUTPUT -o wg0 -d $(wg_ip "$peer") -j DROP; "
    restore+="iptables -D INPUT -i wg0 -s $(wg_ip "$peer") -j DROP; iptables -D OUTPUT -o wg0 -d $(wg_ip "$peer") -j DROP; "
  done
  remote "$isolated" "$cut"
  started=$(date +%s)
  trap 'remote "'"$isolated"'" "'"$restore"'" 2>/dev/null || true' EXIT

  while (( $(date +%s) - started < 75 )); do
    tried=$((tried + 1))
    if acknowledged "$isolated" "$isolated" partition_writes "$tried" 4 minority; then
      acked=$((acked + 1))
    fi
    if [[ -z "$moved" ]]; then
      leader=$(leader_of "$observer" "$isolated")
      if [[ -n "$leader" && "$leader" != "$isolated-$isolated" ]]; then
        moved=$(( $(date +%s) - started ))
        echo "The majority elected $leader for cluster $isolated after $moved s"
      fi
    fi
  done
  if [[ $acked == 0 ]]; then
    pass "the isolated $isolated acknowledged none of its $tried writes"
  else
    fail "the isolated $isolated acknowledged $acked of $tried writes"
  fi
  if [[ -n "$moved" ]]; then
    pass "the majority elected a new leader for $isolated after $moved s"
  else
    fail "the majority did not elect a new leader for $isolated within 75 s"
  fi
  if remote "$isolated" "curl -fs -o /dev/null http://$(wg_ip "$isolated"):$(rest_port "$isolated")/primary"; then
    fail "$isolated still acts as a primary after 75 s alone"
  else
    pass "$isolated stopped acting as a primary"
  fi

  leader=$(leader_of "$observer" "$isolated")
  host=${leader%%-*}
  survived=0
  if [[ -n "$leader" ]]; then
    for id in $(seq 1001 1020); do
      if acknowledged "$host" "$isolated" partition_writes "$id" 10 majority; then
        survived=$((survived + 1))
      fi
    done
  fi
  if [[ $survived == 20 ]]; then
    pass "the majority side acknowledged 20 writes while $isolated was cut off"
  else
    fail "the majority side acknowledged only $survived of 20 writes"
  fi
  local username
  username=$(python3 -c 'import json, sys; print(json.loads(sys.argv[1])["username"])' "$user")
  if python3 - "$(gateway "$observer")" "$username" <<'PY'
import json, sys, time, urllib.request
base, username = sys.argv[1], sys.argv[2]
body = json.dumps({"username": username, "password": "correct horse battery staple"}).encode()
deadline = time.monotonic() + 120
while time.monotonic() < deadline:
    request = urllib.request.Request(base + "/v1/login", data=body, method="POST",
                                     headers={"Host": "localhost", "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            if response.status == 200:
                sys.exit(0)
    except Exception:
        pass
    time.sleep(2)
sys.exit(1)
PY
  then
    pass "a user who lives in $isolated can log in through $observer while $isolated is cut off"
  else
    fail "a user who lives in $isolated cannot log in through $observer while $isolated is cut off"
  fi

  remote "$isolated" "$restore"
  trap - EXIT
  echo "Reconnected $isolated after $(( $(date +%s) - started )) s"
  local rejoined=""
  for _ in $(seq 1 60); do
    if [[ "$(member_state "$observer" "$isolated" "$isolated-$isolated")" == */streaming ]]; then
      rejoined=yes
      break
    fi
    sleep 5
  done
  if [[ -n "$rejoined" ]]; then
    pass "$isolated-$isolated rejoined as a streaming replica"
  else
    fail "$isolated-$isolated did not rejoin as a streaming replica: $(member_state "$observer" "$isolated" "$isolated-$isolated")"
  fi
  local leaders
  leaders=$(leader_count "$observer" "$isolated")
  if [[ "$leaders" == 1 ]]; then
    pass "cluster $isolated has exactly one leader after the partition"
  else
    fail "cluster $isolated has $leaders leaders after the partition"
  fi
  restore_home_leaders >/dev/null
  local kept
  kept=$(sql "$isolated" "SELECT count(*) FROM partition_writes WHERE side = 'majority'")
  if [[ "$kept" == "$survived" ]]; then
    pass "all $survived writes acknowledged by the majority are still there"
  else
    fail "only $kept of $survived writes acknowledged by the majority are still there"
  fi
  wait_for_gateway "$isolated" >/dev/null
  verdict "partition $isolated"
}

failover_load() {
  provider_check
  local lost via pid killed
  lost=$(region_arg "${1:-}")
  via=$(others "$lost" | head -1)
  healthy_start
  echo "Sending traffic to $via for users who live in $lost, then powering $lost off"
  k6_start "$via" failover -e GATEWAY_URL=http://127.0.0.1:8080 -e HOME_URL="http://$(wg_ip "$lost"):8080" \
    -e RATE="${RATE:-50}" -e DURATION=5m
  pid=$K6_PID
  sleep 75
  killed=$(date +%s)
  eval "$(provider_poweroff_command "$lost")" >/dev/null
  echo "$lost is off; traffic keeps running for about 3 more minutes"
  wait "$pid" || true
  if k6_timeline "$via" failover --mark "$lost powered off=$killed" --settle 60; then
    pass "every route through $via works again by the end of the run"
  else
    fail "some routes through $via were still failing at the end of the run"
  fi
  heal "$lost" >/dev/null
  verdict "failover under load ($lost)"
}

quorum() {
  provider_check
  local survivor lost user token tenant status started acked=0
  survivor=$(region_arg "${1:-ap}")
  lost=$(others "$survivor" | xargs)
  healthy_start
  user=$("${HTTP[@]}" user "$(gateway "$survivor")" "alone")
  token=$(python3 -c 'import json, sys; print(json.loads(sys.argv[1])["token"])' "$user")
  tenant="alone-$(date +%s)"
  "${HTTP[@]}" tenant "$(gateway "$survivor")" "$token" "$tenant" >/dev/null
  sql "$survivor" "CREATE TABLE IF NOT EXISTS quorum_writes (id bigint PRIMARY KEY); TRUNCATE quorum_writes;" >/dev/null
  echo "Powering off $lost so that $survivor is left without an etcd majority"
  for region in $lost; do
    eval "$(provider_poweroff_command "$region")" >/dev/null &
  done
  wait
  started=$(date +%s)
  sleep 60

  for id in 1 2 3; do
    if acknowledged "$survivor" "$survivor" quorum_writes "$id" 5; then
      acked=$((acked + 1))
    fi
  done
  if [[ $acked == 0 ]]; then
    pass "$survivor acknowledged no writes without a majority"
  else
    fail "$survivor acknowledged $acked writes without a majority"
  fi
  status=$("${HTTP[@]}" probe "$(gateway "$survivor")" / --host "$tenant.example.test" --timeout 10)
  if [[ "$status" == 200 ]]; then
    pass "an existing tenant is still served by $survivor"
  else
    fail "an existing tenant is not served by $survivor ($status)"
  fi
  status=$(python3 - "$(gateway "$survivor")" "$(python3 -c 'import json, sys; print(json.loads(sys.argv[1])["username"])' "$user")" <<'PY'
import json, sys, urllib.error, urllib.request
body = json.dumps({"username": sys.argv[2], "password": "correct horse battery staple"}).encode()
request = urllib.request.Request(sys.argv[1] + "/v1/login", data=body, method="POST",
                                 headers={"Host": "localhost", "Content-Type": "application/json"})
try:
    with urllib.request.urlopen(request, timeout=15) as response:
        print(response.status)
except urllib.error.HTTPError as error:
    print(error.code)
except Exception:
    print(0)
PY
)
  if [[ "$status" == 200 || "$status" == 503 ]]; then
    pass "logging in without a majority answers $status, not an error page"
  else
    fail "logging in without a majority answers $status"
  fi
  echo "Bringing $lost back after $(( $(date +%s) - started )) s"
  heal $lost >/dev/null
  if acknowledged "$survivor" "$survivor" quorum_writes 100; then
    pass "$survivor accepts writes again once the majority is back"
  else
    fail "$survivor does not accept writes after the majority came back"
  fi
  for region in $REGIONS; do
    status=$("${HTTP[@]}" probe "$(gateway "$region")" / --host "$tenant.example.test" --timeout 10)
    if [[ "$status" == 200 ]]; then
      pass "the tenant is served by $region after recovery"
    else
      fail "the tenant is not served by $region after recovery ($status)"
    fi
  done
  verdict "etcd majority lost ($lost down)"
}

xds_health() {
  remote "$1" "curl -s localhost:9901/clusters" | awk -F'::' -v port="$2" '$1 == "xds" && $2 ~ ":" port "$" && $3 == "health_flags" {print $4}'
}

control_plane() {
  provider_check
  local region user token service other port started live status first
  region=$(region_arg "${1:-us}")
  healthy_start
  user=$("${HTTP[@]}" user "$(gateway "$region")" "cp")
  token=$(python3 -c 'import json, sys; print(json.loads(sys.argv[1])["token"])' "$user")
  first="cp-$(date +%s)"
  "${HTTP[@]}" tenant "$(gateway "$region")" "$token" "$first" --regions "$region" >/dev/null
  for service in control-plane control-plane-2; do
    if [[ $service == control-plane ]]; then
      other=18001
      port=18000
    else
      other=18000
      port=18001
    fi
    echo "Killing $service in $region"
    dc "$region" "kill $service" >/dev/null 2>&1
    started=$(date +%s)
    for _ in $(seq 1 30); do
      if [[ "$(xds_health "$region" "$port")" != healthy && "$(xds_health "$region" "$other")" == healthy ]]; then
        break
      fi
      sleep 1
    done
    if [[ "$(xds_health "$region" "$other")" == healthy ]]; then
      pass "Envoy in $region marked $service down after $(( $(date +%s) - started )) s and kept the other control plane"
    else
      fail "Envoy in $region has no healthy control plane after $service died"
    fi
    live=$("${HTTP[@]}" tenant "$(gateway "$region")" "$token" "cp-$service-$(date +%s)" --regions "$region" --timeout 90 || true)
    if [[ "$live" == *'"live": true'* ]]; then
      pass "a new tenant went live in $region without $service ($live)"
    else
      fail "a new tenant did not go live in $region without $service ($live)"
    fi
    status=$("${HTTP[@]}" probe "$(gateway "$region")" / --host "$first.example.test")
    if [[ "$status" == 200 ]]; then
      pass "an existing tenant kept working in $region without $service"
    else
      fail "an existing tenant stopped working in $region without $service ($status)"
    fi
    dc "$region" "up -d $service" >/dev/null 2>&1
    wait_healthy "$region" "$service"
    for _ in $(seq 1 30); do
      if [[ "$(xds_health "$region" "$port")" == healthy ]]; then
        break
      fi
      sleep 1
    done
  done
  verdict "control plane failover in $region"
}

security() {
  provider_check
  healthy_start
  local status=0
  echo "Forged identity headers"
  "${HTTP[@]}" spoofing "$(gateway eu)" eu || status=1
  echo "Tenant backends that point inside"
  "${HTTP[@]}" egress "$(gateway us)" us || status=1
  echo "Revoking a token and banning a user"
  "${HTTP[@]}" propagation --eu "$(gateway eu)" --us "$(gateway us)" --ap "$(gateway ap)" \
    --sql "$ROOT/deploy/hetzner/scenarios.sh sql" || status=1
  return $status
}

rolling() {
  provider_check
  local via=${1:-us} home pid marks=() region service
  via=$(region_arg "$via")
  home=$(others "$via" | head -1)
  healthy_start
  echo "Restarting every service, one at a time, while $via serves users who live in $home"
  k6_start "$via" rolling -e GATEWAY_URL=http://127.0.0.1:8080 -e HOME_URL="http://$(wg_ip "$home"):8080" \
    -e RATE="${RATE:-50}" -e DURATION=60m
  pid=$K6_PID
  sleep 40
  for region in $REGIONS; do
    for service in identity identity-2 edge-sidecar edge-sidecar-2 broker broker-2 control-plane control-plane-2; do
      marks+=(--mark "$region $service restarted=$(date +%s)")
      dc "$region" "up -d --no-deps --force-recreate $service" >/dev/null 2>&1
      wait_healthy "$region" "$service"
      sleep 5
    done
    wait_for_gateway "$region" >/dev/null
  done
  sleep 40
  remote "$via" "docker stop -t 30 k6-rolling" >/dev/null 2>&1 || true
  wait "$pid" || true
  if k6_timeline "$via" rolling "${marks[@]}"; then
    pass "traffic recovered after every restart"
  else
    fail "traffic was still failing at the end"
  fi
  verdict "rolling restart"
}

memory() {
  local region
  for region in $REGIONS; do
    remote "$region" "docker stats --no-stream --format '{{.Name}} {{.MemUsage}}'" \
      | grep -E 'identity|sidecar|broker|control-plane|envoy' | sed "s/^/  $region /"
  done
}

soak() {
  provider_check
  local duration=${SOAK_DURATION:-30m} region pids=() failed=0
  healthy_start
  echo "Memory before the soak:"
  memory
  for region in $REGIONS; do
    remote "$region" "mkdir -p /tmp/k6 && docker run --rm -i -u 0 --network host -v /tmp/k6:/out -e GATEWAY_URL=http://127.0.0.1:8080 -e RATE=${RATE:-50} -e DURATION=$duration $K6_IMAGE run --quiet --summary-export=/out/soak.json -" \
      < "$ROOT/tests/load/gateway.js" > "$STATE/k6-soak-$region.log" 2>&1 &
    pids+=($!)
  done
  for pid in "${pids[@]}"; do
    wait "$pid" || true
  done
  echo "Memory after the soak:"
  memory
  for region in $REGIONS; do
    if remote "$region" "cat /tmp/k6/soak.json" | python3 -c '
import json, sys
metrics = json.load(sys.stdin)["metrics"]
failed = metrics["http_req_failed"].get("value", metrics["http_req_failed"].get("rate", 1))
duration = metrics["http_req_duration"]
count = int(metrics["http_reqs"]["count"])
print("  %s: %d requests, %.3f %% failed, p95 %.1f ms, p99 %.1f ms, max %.0f ms"
      % (sys.argv[1], count, 100 * failed, duration["p(95)"], duration.get("p(99)", 0), duration["max"]))
sys.exit(0 if failed < 0.01 and duration["p(95)"] < 200 else 1)' "$region"; then
      pass "$region held up for $duration"
    else
      fail "$region did not hold up for $duration (see $STATE/k6-soak-$region.log)"
      failed=1
    fi
  done
  verdict "soak for $duration"
}

replicas_streaming() {
  local observer=$1 cluster
  for cluster in $REGIONS; do
    if ! dc "$observer" "exec -T db-$cluster /opt/patroni/bin/patronictl -c /etc/patroni.yml list -f json" 2>/dev/null \
      | python3 -c 'import json, sys; members = json.load(sys.stdin); sys.exit(0 if all(m["Role"] == "Leader" or m["State"] == "streaming" for m in members) and len(members) == 3 else 1)'; then
      return 1
    fi
  done
}

can_log_in() {
  python3 - "$1" "$2" "$3" <<'PY'
import json, sys, time, urllib.request
base, username, seconds = sys.argv[1], sys.argv[2], float(sys.argv[3])
body = json.dumps({"username": username, "password": "correct horse battery staple"}).encode()
deadline = time.monotonic() + seconds
while time.monotonic() < deadline:
    request = urllib.request.Request(base + "/v1/login", data=body, method="POST",
                                     headers={"Host": "localhost", "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            if response.status == 200:
                sys.exit(0)
    except Exception:
        pass
    time.sleep(2)
sys.exit(1)
PY
}

lossy() {
  provider_check
  local loss=${LOSS:-2%} region pid
  healthy_start
  echo "Dropping $loss of the packets between regions, with jitter"
  for region in $REGIONS; do
    remote "$region" "tc qdisc replace dev wg0 root netem loss $loss delay 10ms 10ms distribution normal"
  done
  trap 'for r in $REGIONS; do remote "$r" "tc qdisc del dev wg0 root 2>/dev/null || true"; done' EXIT
  k6_start us lossy -e GATEWAY_URL=http://127.0.0.1:8080 -e HOME_URL="http://$(wg_ip eu):8080" \
    -e RATE="${RATE:-50}" -e DURATION=2m
  pid=$K6_PID
  wait "$pid" || true
  local report
  report=$(k6_timeline us lossy --settle 30 || true)
  echo "$report"
  if python3 -c '
import re, sys
rates = [float(r) for r in re.findall(r"failed \(([0-9.]+) %\)", sys.stdin.read())]
sys.exit(0 if rates and max(rates) < 1.0 else 1)' <<< "$report"; then
    pass "every route stayed under 1 % errors with $loss packet loss"
  else
    fail "some route went over 1 % errors with $loss packet loss"
  fi
  if replicas_streaming us; then
    pass "every replica kept streaming with $loss packet loss"
  else
    fail "some replica stopped streaming with $loss packet loss"
  fi
  for region in $REGIONS; do
    remote "$region" "tc qdisc del dev wg0 root 2>/dev/null || true"
  done
  trap - EXIT
  if [[ -f "$STATE/latency" && "$PROVIDER" != hcloud ]]; then
    "$ROOT/deploy/local/latency.sh" on >/dev/null
  fi
  verdict "packet loss ($loss)"
}

stopped_services() {
  remote "$1" "for id in \$(docker ps -aq --filter label=com.docker.compose.project --filter status=exited); do
    docker inspect -f '{{.HostConfig.RestartPolicy.Name}} {{.Name}}' \$id; done" \
    | awk '$1 == "unless-stopped" || $1 == "always" { sub("^/", "", $2); print $2 }' | xargs
}

disk_full() {
  provider_check
  local full observer user username started leader moved="" kept
  full=$(region_arg "${1:-}")
  observer=$(others "$full" | head -1)
  healthy_start
  sql "$full" "CREATE TABLE IF NOT EXISTS disk_writes (id bigint PRIMARY KEY); TRUNCATE disk_writes;" >/dev/null
  local acked=0
  for id in $(seq 1 50); do
    if acknowledged "$full" "$full" disk_writes "$id"; then
      acked=$((acked + 1))
    fi
  done
  user=$("${HTTP[@]}" user "$(gateway "$full")" "full")
  username=$(python3 -c 'import json, sys; print(json.loads(sys.argv[1])["username"])' "$user")
  echo "Filling the disk of $full after $acked acknowledged writes"
  remote "$full" 'fallocate -l "$(df --output=avail -B1 / | tail -1)" /var/tmp/triedge-fill 2>/dev/null || true; dd if=/dev/zero of=/var/tmp/triedge-fill2 bs=1M 2>/dev/null || true; df -h / | tail -1'
  trap 'remote "'"$full"'" "rm -f /var/tmp/triedge-fill /var/tmp/triedge-fill2" 2>/dev/null || true' EXIT
  started=$(date +%s)
  while (( $(date +%s) - started < 420 )); do
    leader=$(leader_of "$observer" "$full")
    if [[ -n "$leader" && "$leader" != "$full-$full" ]]; then
      moved=$(( $(date +%s) - started ))
      break
    fi
    sleep 5
  done
  if [[ -n "$moved" ]]; then
    pass "cluster $full moved its leader to $leader $moved s after the disk filled up"
  else
    fail "cluster $full kept its leader on the full disk for 7 minutes"
  fi
  if can_log_in "$(gateway "$observer")" "$username" 120; then
    pass "a user who lives in $full can log in through $observer while the disk is full"
  else
    fail "a user who lives in $full cannot log in through $observer while the disk is full"
  fi
  if [[ -n "$moved" ]]; then
    kept=$(member_psql "${leader%%-*}" "$full" "SELECT count(*) FROM disk_writes" | head -1 | tr -d '[:space:]')
    if [[ "$kept" == "$acked" ]]; then
      pass "all $acked acknowledged writes are on the new leader"
    else
      fail "the new leader has $kept of $acked acknowledged writes"
    fi
  fi
  remote "$full" "rm -f /var/tmp/triedge-fill /var/tmp/triedge-fill2"
  trap - EXIT
  echo "Freed the disk of $full after $(( $(date +%s) - started )) s"
  local back=""
  for _ in $(seq 1 60); do
    if [[ "$(member_state "$observer" "$full" "$full-$full")" =~ ^(Leader/running|.*/streaming)$ ]]; then
      back=yes
      break
    fi
    sleep 5
  done
  if [[ -n "$back" ]]; then
    pass "$full-$full came back on its own once the disk had room"
  else
    fail "$full-$full did not come back on its own: $(member_state "$observer" "$full" "$full-$full")"
  fi
  local stopped="unknown" etcd=""
  for _ in $(seq 1 36); do
    stopped=$(stopped_services "$full")
    if [[ -z "$stopped" ]] && dc "$full" "exec -T etcd etcdctl endpoint health --cluster" >/dev/null 2>&1; then
      etcd=healthy
      break
    fi
    sleep 5
  done
  if [[ -z "$stopped" && -n "$etcd" ]]; then
    pass "every service in $full runs again and etcd has all three members"
  else
    fail "$full did not recover fully; stopped: ${stopped:-none}, etcd: ${etcd:-unhealthy}"
  fi
  restore_home_leaders >/dev/null
  wait_for_gateway "$full" >/dev/null
  verdict "disk full in $full"
}

refresh() {
  provider_check
  local region service
  bundle
  distribute
  each write_env
  each build_images
  for region in $REGIONS; do
    for service in $APP_SERVICES; do
      dc "$region" "up -d --no-deps $service" >/dev/null 2>&1
      wait_healthy "$region" "$service"
    done
    wait_for_gateway "$region"
  done
}

case "${1:-}" in
  refresh) refresh ;;
  sql) shift; sql "$@" ;;
  partition) shift; partition "$@" ;;
  failover-load) shift; failover_load "$@" ;;
  quorum) shift; quorum "$@" ;;
  control-plane) shift; control_plane "$@" ;;
  security) security ;;
  rolling) shift; rolling "$@" ;;
  soak) soak ;;
  lossy) lossy ;;
  disk-full) shift; disk_full "$@" ;;
  *) echo "Usage: deploy/hetzner/scenarios.sh {refresh|partition [region]|failover-load [region]|quorum [survivor]|control-plane [region]|security|rolling [region]|soak|lossy|disk-full [region]|sql <cluster> <statement>}" >&2; exit 1 ;;
esac
