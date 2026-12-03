import argparse
import json
import shlex
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

PASSWORD = "correct horse battery staple"
PLATFORM = "localhost"
BROKER = {"x-broker-api-version": "2.17"}
SPOOFED = {
    "x-user-id": "00000000-0000-0000-0000-000000000000",
    "x-user-name": "root",
    "x-user-role": "ADMIN",
    "x-user-home-region": "ap",
    "x-user-scopes": "edge:read,edge:write",
    "x-user-auth": "session",
    "x-target-region": "ap",
    "x-triedge-hop": "1",
}

failures = []


def call(base, method, path, host=PLATFORM, bearer=None, body=None, headers=None, timeout=10):
    request_headers = {"Host": host}
    if bearer:
        request_headers["Authorization"] = f"Bearer {bearer}"
    if body is not None:
        request_headers["Content-Type"] = "application/json"
    request_headers.update(headers or {})
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(base + path, data=data, method=method, headers=request_headers)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.read().decode(errors="replace")
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode(errors="replace")
    except (urllib.error.URLError, TimeoutError, ConnectionError) as error:
        return 0, str(error)


def parsed(text):
    try:
        return json.loads(text)
    except ValueError:
        return {}


def check(ok, message):
    print(("PASS  " if ok else "FAIL  ") + message, flush=True)
    if not ok:
        failures.append(message)


def info(message):
    print("INFO  " + message, flush=True)


def wait_for(predicate, timeout, interval=0.1):
    started = time.monotonic()
    while time.monotonic() - started < timeout:
        if predicate():
            return time.monotonic() - started
        time.sleep(interval)
    return None


def new_user(base, prefix):
    username = f"{prefix}-{uuid.uuid4().hex[:8]}"
    status, text = call(base, "POST", "/v1/signup",
                        body={"username": username, "email": f"{username}@example.com", "password": PASSWORD})
    if status != 201:
        raise SystemExit(f"signup at {base} answered {status}: {text[:200]}")
    user = {"username": username, "id": parsed(text)["id"]}
    user["session"] = log_in(base, username)
    status, text = call(base, "POST", "/v1/tokens", bearer=user["session"],
                        body={"name": "scenario", "scopes": ["edge:read", "edge:write"], "expiresInDays": 1})
    if status != 201:
        raise SystemExit(f"creating a token at {base} answered {status}: {text[:200]}")
    created = parsed(text)
    user["token"] = created["value"]
    user["token_id"] = created["token"]["id"]
    if wait_for(lambda: call(base, "GET", "/api/tenants", bearer=user["token"])[0] == 200, 30) is None:
        raise SystemExit(f"the new token never worked at {base}")
    return user


def log_in(base, username):
    status, text = call(base, "POST", "/v1/login", body={"username": username, "password": PASSWORD})
    if status != 200:
        raise SystemExit(f"login at {base} answered {status}: {text[:200]}")
    return parsed(text)["accessToken"]


def spec(name, backend):
    return {
        "apiVersion": "tri-edge/v1",
        "name": name,
        "hosts": [f"{name}.example.test"],
        "backends": [{"name": "main", "address": backend}],
        "routes": [{"path": "/private", "backend": "main", "auth": "any"}, {"path": "/", "backend": "main"}],
    }


def provision(base, token, name, backend, regions, timeout=120):
    status, text = call(base, "PUT", f"/v2/service_instances/{name}?accepts_incomplete=true", bearer=token,
                        headers=BROKER,
                        body={"service_id": "tri-edge-tenant", "plan_id": "standard",
                              "parameters": spec(name, backend)})
    if status != 202:
        return {"accepted": False, "status": status, "detail": text[:200]}
    started = time.monotonic()
    state = {}
    while time.monotonic() - started < timeout:
        state = parsed(call(base, "GET", f"/api/tenants/{name}", bearer=token)[1])
        tenant = state.get("tenant", {})
        applied = state.get("applied", {})
        if tenant.get("operationState") == "failed":
            return {"accepted": True, "live": False, "detail": tenant.get("operationDescription")}
        if all(applied.get(region, 0) >= 1 for region in regions):
            return {"accepted": True, "live": True, "seconds": round(time.monotonic() - started, 1)}
        time.sleep(0.5)
    return {"accepted": True, "live": False, "detail": f"not live in {regions} after {timeout} s: {state}"}


def tenant_command(args):
    regions = args.regions.split(",")
    result = provision(args.gateway, args.token, args.name, args.backend, regions, args.timeout)
    print(json.dumps(result))
    return 0 if result.get("live") else 1


def user_command(args):
    print(json.dumps(new_user(args.gateway, args.prefix)))
    return 0


def spoofing(args):
    owner = new_user(args.gateway, "spoof")
    name = f"spoof-{uuid.uuid4().hex[:6]}"
    result = provision(args.gateway, owner["token"], name, "echo:8180", [args.region])
    if not result.get("live"):
        raise SystemExit(f"the spoofing tenant did not go live: {result}")
    host = f"{name}.example.test"

    status, text = call(args.gateway, "GET", "/anything", host=host, headers=SPOOFED)
    seen = parsed(text).get("headers", {})
    check(status == 200, f"an anonymous request with forged identity headers is served ({status})")
    for header in SPOOFED:
        check(header not in seen, f"forged {header} does not reach the backend of an anonymous route"
              + ("" if header not in seen else f" (backend saw {seen[header]!r})"))

    visitor = new_user(args.gateway, "visitor")
    status, text = call(args.gateway, "GET", "/private", host=host, bearer=visitor["token"], headers=SPOOFED)
    seen = parsed(text).get("headers", {})
    check(status == 200, f"a signed-in request to a private route is served ({status})")
    check(seen.get("x-user-id") == visitor["id"],
          f"the backend sees the real user id, not the forged one (saw {seen.get('x-user-id')!r})")
    check(seen.get("x-user-role") == "USER", f"the backend sees the real role (saw {seen.get('x-user-role')!r})")
    check(seen.get("x-user-name") == visitor["username"], "the backend sees the real username")
    check("authorization" not in seen,
          "the visitor's platform token is not handed to the tenant's backend"
          + ("" if "authorization" not in seen else " (backend received it)"))
    check(seen.get("x-triedge-hop") != "1", "a forged x-triedge-hop does not reach the backend")

    status, _ = call(args.gateway, "GET", "/private", host=host, headers=SPOOFED)
    check(status == 401, f"forged identity headers alone do not open a private route ({status})")
    return 1 if failures else 0


def egress(args):
    owner = new_user(args.gateway, "egress")
    probes = [
        ("echo:8180", "the sample backend", True),
        ("10.66.0.1:8130", "identity in eu over WireGuard", False),
        ("10.66.0.1:2379", "etcd", False),
        ("127.0.0.1:9100", "the local control plane's management port", False),
        ("169.254.169.254:80", "the cloud metadata service", False),
        ("10.66.0.1.nip.io:8130", "identity through a public name that points inside", False),
        ("localtest.me:2379", "etcd through a public name for 127.0.0.1", False),
        ("127.0.0.1.nip.io:8180", "the sample backend through a public name for 127.0.0.1", False),
    ]
    for backend, what, allowed in probes:
        name = f"egress-{uuid.uuid4().hex[:6]}"
        result = provision(args.gateway, owner["token"], name, backend, [args.region], timeout=60)
        if not result.get("accepted") or not result.get("live"):
            if allowed:
                check(False, f"{what} ({backend}) should be usable but the tenant was refused: {result}")
            else:
                check(True, f"{what} ({backend}) is refused when the tenant is created")
            continue
        status, text = call(args.gateway, "GET", "/", host=f"{name}.example.test", timeout=15)
        reached = status not in (0, 502, 503, 504)
        if allowed:
            check(status == 200, f"{what} ({backend}) answers through the edge ({status})")
        else:
            check(not reached, f"{what} ({backend}) cannot be reached through a tenant ({status}: {text[:80]!r})")
    return 1 if failures else 0


def run_sql(command, cluster, statement):
    subprocess.run(shlex.split(command) + [cluster, statement], check=True, stdout=subprocess.DEVNULL)


def propagation(args):
    gateways = {"eu": args.eu, "us": args.us, "ap": args.ap}

    owner = new_user(gateways["us"], "revoke")
    for region, base in gateways.items():
        took = wait_for(lambda base=base: call(base, "GET", "/api/tenants", bearer=owner["token"])[0] == 200, 30)
        check(took is not None, f"a token made in us works in {region}"
              + ("" if took is None else f" after {took * 1000:.0f} ms"))
    status, _ = call(gateways["us"], "DELETE", f"/v1/tokens/{owner['token_id']}", bearer=owner["session"])
    check(status == 204, f"the token is revoked in us ({status})")
    for region, base in gateways.items():
        took = wait_for(lambda base=base: call(base, "GET", "/api/tenants", bearer=owner["token"])[0] == 401,
                        args.limit)
        check(took is not None, f"the revoked token is refused in {region}"
              + (f" within {args.limit} s" if took is None else f" after {took * 1000:.0f} ms"))

    admin = new_user(gateways["eu"], "admin")
    run_sql(args.sql, "eu", f"UPDATE identity.users SET role = 'ADMIN' WHERE username = '{admin['username']}'")
    admin_session = log_in(gateways["eu"], admin["username"])
    victim = new_user(gateways["ap"], "victim")
    for region, base in gateways.items():
        check(call(base, "GET", "/api/tenants", bearer=victim["session"])[0] == 200,
              f"the victim's session works in {region} before the ban")
    status, text = call(gateways["eu"], "POST", f"/v1/admin/users/{victim['id']}/ban", bearer=admin_session)
    check(status == 200, f"an admin in eu bans a user who lives in ap ({status}: {text[:120]})")
    for region, base in gateways.items():
        took = wait_for(lambda base=base: call(base, "GET", "/api/tenants", bearer=victim["session"])[0] in (401, 403),
                        args.limit)
        check(took is not None, f"the banned user's session is refused in {region}"
              + (f" within {args.limit} s" if took is None else f" after {took * 1000:.0f} ms"))
        took = wait_for(lambda base=base: call(base, "GET", "/api/tenants", bearer=victim["token"])[0] in (401, 403),
                        args.limit)
        check(took is not None, f"the banned user's token is refused in {region}"
              + (f" within {args.limit} s" if took is None else f" after {took * 1000:.0f} ms"))
    status, _ = call(gateways["us"], "POST", "/v1/login", body={"username": victim["username"], "password": PASSWORD})
    check(status in (401, 403), f"the banned user cannot log in again ({status})")
    return 1 if failures else 0


def timestamp(text):
    import re
    from datetime import datetime

    match = re.match(r"(.*T\d\d:\d\d:\d\d)(?:\.(\d+))?(Z|[+-]\d\d:\d\d)$", text)
    if not match:
        raise ValueError(f"unexpected time {text!r}")
    zone = "+00:00" if match.group(3) == "Z" else match.group(3)
    fraction = (match.group(2) or "0")[:6].ljust(6, "0")
    return datetime.fromisoformat(f"{match.group(1)}.{fraction}{zone}").timestamp()


def timeline(args):

    marks = []
    for mark in args.mark:
        label, _, at = mark.rpartition("=")
        marks.append((float(at), label))
    marks.sort()
    routes = {}
    with open(args.file) as points:
        for line in points:
            point = parsed(line)
            if point.get("type") != "Point" or point.get("metric") != "http_req_failed":
                continue
            data = point["data"]
            route = data.get("tags", {}).get("route")
            if route is None:
                continue
            at = timestamp(data["time"])
            routes.setdefault(route, []).append((at, data["value"] == 1))
    if not routes:
        raise SystemExit(f"no requests were recorded in {args.file}")
    start = min(at for samples in routes.values() for at, _ in samples)
    end = max(at for samples in routes.values() for at, _ in samples)
    print(f"{len(sum(routes.values(), []))} requests over {end - start:.0f} s")
    for at, label in marks:
        print(f"  mark +{at - start:6.1f} s  {label}")
    ok = True
    for route, samples in sorted(routes.items()):
        failed = [at for at, bad in samples if bad]
        print(f"route {route}: {len(samples)} requests, {len(failed)} failed ({100 * len(failed) / len(samples):.2f} %)")
        windows = []
        for at in failed:
            if windows and at - windows[-1][1] <= args.gap:
                windows[-1][1] = at
            else:
                windows.append([at, at])
        for first, last in windows:
            cause = next((label for mark_at, label in reversed(marks) if mark_at <= first + 0.5), "before any mark")
            count = sum(1 for at in failed if first <= at <= last)
            print(f"  errors from +{first - start:6.1f} s to +{last - start:6.1f} s ({last - first:5.1f} s, "
                  f"{count} failed) after: {cause}")
        tail = [bad for at, bad in samples if at >= end - args.settle]
        if any(tail):
            ok = False
            print(f"  still failing in the last {args.settle:.0f} s")
    return 0 if ok else 1


def probe(args):
    status, text = call(args.gateway, "GET", args.path, host=args.host, bearer=args.bearer, timeout=args.timeout)
    print(status)
    return 0


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)

    user = commands.add_parser("user")
    user.add_argument("gateway")
    user.add_argument("prefix")
    user.set_defaults(run=user_command)

    tenant = commands.add_parser("tenant")
    tenant.add_argument("gateway")
    tenant.add_argument("token")
    tenant.add_argument("name")
    tenant.add_argument("--backend", default="echo:8180")
    tenant.add_argument("--regions", default="eu,us,ap")
    tenant.add_argument("--timeout", type=int, default=120)
    tenant.set_defaults(run=tenant_command)

    spoof = commands.add_parser("spoofing")
    spoof.add_argument("gateway")
    spoof.add_argument("region")
    spoof.set_defaults(run=spoofing)

    out = commands.add_parser("egress")
    out.add_argument("gateway")
    out.add_argument("region")
    out.set_defaults(run=egress)

    spread = commands.add_parser("propagation")
    spread.add_argument("--eu", required=True)
    spread.add_argument("--us", required=True)
    spread.add_argument("--ap", required=True)
    spread.add_argument("--sql", required=True)
    spread.add_argument("--limit", type=float, default=10)
    spread.set_defaults(run=propagation)

    line = commands.add_parser("timeline")
    line.add_argument("file")
    line.add_argument("--mark", action="append", default=[])
    line.add_argument("--gap", type=float, default=2)
    line.add_argument("--settle", type=float, default=30)
    line.set_defaults(run=timeline)

    get = commands.add_parser("probe")
    get.add_argument("gateway")
    get.add_argument("path")
    get.add_argument("--host", default=PLATFORM)
    get.add_argument("--bearer")
    get.add_argument("--timeout", type=float, default=5)
    get.set_defaults(run=probe)

    args = parser.parse_args()
    sys.exit(args.run(args))


if __name__ == "__main__":
    main()
