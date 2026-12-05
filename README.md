# I was laid off by Atlassian

No, not me.

In May 2026, Vasilios Syrakis was laid off by Atlassian after almost eight years on their edge team. Instead of quietly moving on, he recorded a 38-minute video walking through the systems he had built: a self-service broker that let any team spin up their own load balancer, a control plane that kept thousands of Envoy proxies configured, and a sidecar that handled authentication and rate limiting for Jira, Confluence and Bitbucket.

I watched it twice and wanted to build it myself. This repo is that attempt, and the name is a nod to the video that started it.

## What I'm building

A small-scale version of that edge platform. A visual walkthrough of the services, how they talk to each other and every test is on the [project page](https://0xefeba.github.io/I-was-laid-off-by-Atlassian/tri-edge.html).

I kept it to the parts that make the idea work and dropped everything around them, so each claim below is backed by a test you can rerun:

- A team registers a service through an Open Service Broker API, and it goes live behind Envoy in seconds without anyone touching the proxy.
- A bad config never reaches the proxies. Every version is checked by a real Envoy binary first, and any earlier version can be rolled back to.
- One tenant can't hurt another or the platform, by accident or on purpose: no stealing hosts, no pointing backends at internal services, no injecting config.
- The edge decides who you are. The sidecar checks sessions and access tokens, and identity headers sent by clients never reach a backend.
- Every user and tenant lives in a home region, and if a whole region goes down no acknowledged write is lost and its users are served from the region that took over.

## How it fits together

| Service | What it does |
| :--- | :--- |
| identity | Sign-up, login, short-lived JWTs, refresh cookies and personal access tokens |
| edge-sidecar | Answers Envoy's ext_authz checks from memory and strips forged identity headers |
| broker | Open Service Broker API for creating, updating, rolling back and deleting tenants |
| control-plane | Turns tenants into Envoy configuration, validates it and pushes it live over xDS |
| echo | A tiny backend that echoes requests, used as a tenant in tests |

## Three regions

Each region runs the full stack: Envoy, the sidecar, the control plane, identity, the broker and echo. Data is split by home region: a user who signs up in Singapore lives in the `ap` database, a tenant lives where its owner lives.

```
        Germany (eu)              US (us)                Singapore (ap)
   eu database  (primary)   us database  (primary)   ap database  (primary)
   us database  (standby)   ap database  (standby)   eu database  (standby)
   ap database  (standby)   eu database  (standby)   us database  (standby)
   etcd ◀──────────────────▶ etcd ◀────────────────▶ etcd
    ▲                                                 ▲
    └─────────────────────────────────────────────────┘

   Monitoring (Germany): Prometheus, Loki, Tempo, Grafana and the test runner
```

- Each database is a Patroni cluster with a standby on both other continents. A write is acknowledged only after one of them has it.
- When a region dies, Patroni promotes the standby that has every acknowledged write, and the sidecars start sending that region's users to wherever its database now lives.
- Reads that don't belong to anyone, like serving tenant traffic, are answered by the nearest region.

`deploy/hetzner/regions.sh up` builds this on four servers, one per region joined by WireGuard plus one for monitoring, and `deploy/hetzner/regions.sh test` runs 25 checks against it: it powers off each region in turn, cuts one off the network, fills a disk, drops packets and restarts every service under load. Signed images of every commit on `main` are published to GHCR, and `deploy/hetzner/regions.sh deploy <sha>` updates the regions one at a time ([docs/deploy.md](docs/deploy.md)). The latest full run on three continents passed 25 of 25 checks; the numbers are below and the raw logs are in [docs/results/2026-12-05-hetzner](docs/results/2026-12-05-hetzner).

## Results

**Tenant lifecycle.** A tenant is created, serves traffic through Envoy, gets a new host, rolls back and is deleted in about six seconds end to end (`tests/e2e`).

**Region loss.** Three PostgreSQL servers stand in for three regions. Writes run nonstop, the primary is killed mid-write, and the most up-to-date standby is promoted (`tests/region-loss`):

| Replication | Acknowledged writes | Lost after the region died |
| :--- | ---: | ---: |
| Synchronous, `ANY 1 (us, ap)` | 429 | 0 |
| Asynchronous, for comparison | 100 | 100 |

**Load.** k6 sends traffic through the gateway, 80% to a public route and 20% to a route that needs a token, so every request goes through the auth sidecar. Everything runs on one laptop inside a 2-CPU Docker VM, k6 included (`tests/load`):

| Rate | p95 latency | Failed requests |
| :--- | ---: | ---: |
| 100 requests/s for 2 minutes | 18–40 ms | 0.09–0.15% |
| 200 requests/s for 2 minutes | 700 ms | 2.2% (the VM runs out of CPU) |

That is about 360,000 requests an hour on a laptop. These numbers are from warmed-up services; in the first minute after a restart p95 climbs to around 230 ms while the JVMs warm up.

**Three continents.** Four Hetzner servers: one region each in Germany, the US and Singapore, joined by WireGuard, plus one for monitoring. The full run passed 25 of 25 checks in one go, with no manual steps (`deploy/hetzner/regions.sh test`):

| What we did | What happened |
| :--- | :--- |
| Powered off one region's server mid-write, for each of the three regions | Its users could sign in again from another region after 27–42 s. 2,865 writes were acknowledged and 0 were lost |
| Brought each region back | It rejoined as a standby and leadership went back home every time |
| Cut Germany off from the other two regions for 130 s | Germany accepted none of its 43 writes, the other two elected a new leader in 39 s, and there was never more than one leader |
| Powered off Germany during 5 minutes of traffic | Public and private routes had 0 errors; requests that write German users' data failed for ~31 s while a new leader was elected |
| Powered off two regions at once | The last region refused writes and kept serving existing tenants; everything came back once the others returned |
| Killed the control plane | Envoy kept serving, and a new tenant still went live in 2.6 s through the second copy |
| Sent forged identity headers and pointed tenants at internal addresses | 42 of 42 security checks passed. No forged header reached a backend and every internal address was rejected |
| Banned a user and revoked a token | The ban and revocation took effect on all three continents in under 1 s |
| Restarted all 24 services one by one under traffic | 27,932 requests, 0 errors |
| Dropped 2% of packets between regions and added jitter | 6,001 requests, 0 errors |
| Filled Germany's database disk | Leadership moved to the US in 92 s with all writes kept, and Germany recovered by itself once the disk was freed |
| Sent load through the auth sidecar | p95 latency of 2.98 ms |
| Ran all three regions for 30 minutes | 270,030 requests, 0 errors |

## Running it

```bash
scripts/dev.sh up
scripts/dev.sh app
pnpm --filter @tri-edge/e2e test
./gradlew :tests:region-loss:test
scripts/dev.sh load
```

On Hetzner:

```bash
deploy/hetzner/regions.sh up
deploy/hetzner/regions.sh test
deploy/hetzner/regions.sh down
```

Grafana at http://localhost:3000 opens the tri-edge overview dashboard: requests, errors and latency per region, where each database primary runs, how fast changes reach the other regions, and the alerts that are firing. On Hetzner the same dashboard runs on a fourth server and opens with `deploy/hetzner/regions.sh grafana`.

## Stack

Java 21 and Spring Boot for the services, Envoy at the edge with a Java xDS control plane, PostgreSQL with Patroni for automatic failover, etcd for leader election and global name reservations, WireGuard between regions, Hetzner servers on three continents, Playwright for end-to-end tests, k6 for load, and Prometheus, Loki, Tempo and Grafana for metrics, logs and traces.

## Credit

All credit for the original design goes to Vasilios Syrakis and the Atlassian edge team. Go watch his video, it's worth it.
