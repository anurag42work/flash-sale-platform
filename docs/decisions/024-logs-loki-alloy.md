# Decision 024: logs in Grafana with Loki + Grafana Alloy

**Status:** accepted (continuation step C1, 2026-12-14) · **Scope:** `deploy/compose.obs.yml` (loki, alloy),
`deploy/loki/loki.yml`, `deploy/alloy/config.alloy`, Grafana datasources (Loki; Zipkin traces-to-logs), dashboard 1,
`scripts/vm/lib.sh` (`wait_healthy`), `scripts/ci/stack.sh` (`obs-check`)

## Problem
Since step 4.2 every service logs one JSON line per event with `traceId`, `correlationId` and `userId`, but the
lines lived only in `docker logs` on the VM: to follow one order you had to SSH in and grep five containers, and a
redeploy deleted the evidence (the failure drills lost logs that way). Metrics (Prometheus) and traces (Zipkin)
were in Grafana; logs were not.

## Choices
| Choice | Why | Alternative → trade-off |
|---|---|---|
| **Loki** (single binary, filesystem storage, 3 days) | Indexes only a few labels and stores the lines compressed: small (33 MiB idle on the laptop) and fits the 12 GB VM next to everything else; queried from the Grafana we already have | **Elasticsearch/OpenSearch** → full-text index on every field, fast arbitrary search, but 1-2 GB heap minimum and its own UI; too heavy for this VM |
| **Labels only `service`, `container`, `level`** | Each label combination is a stream with its own index entry and chunks. `traceId`/`userId`/`correlationId` have a new value per request: as labels they would create a stream per request (cardinality) | Label by `traceId` → instant lookup, but Loki's index explodes. Instead: `{service="order-service"} \| json \| correlationId="…"` or `\|= "<traceId>"` filters at query time over a few streams |
| `level` as a label | 4 values; "errors per service" becomes a cheap label query (dashboard 1) | Parse the level at query time → no label, every error query reads all lines |
| Loki's automatic `service_name` label off (`discover_service_name: []`) | Loki 3 copies `service` into `service_name` by default (seen on the laptop): a duplicate | Keep it → harmless (same streams) but confusing in queries and the label guard |
| **Grafana Alloy** as the collector | Grafana's current agent; Promtail (the plan's choice) is end-of-life (feature-frozen, support ending in 2026) | Promtail → simpler YAML, smallest, the plan's wording, but deprecated; Fluent Bit → general and small, but a second config language and Loki is only one of its outputs |
| Alloy reads containers through the **Docker socket** (`:ro`) | Discovers containers and their compose service name by itself (the `service` label), follows new containers within 10 s, only the `flashsale` project | Tail `/var/lib/docker/containers/*/*-json.log` → no Docker API, but only container ids (no service name) and root-only files. **Risk accepted:** whoever can use the Docker API controls the host; `:ro` only protects the socket file. Alloy has no published port with write access; its UI port isn't published |
| Alloy's position file on a volume | A restart continues where it stopped instead of sending recent lines again | No volume → duplicates in Loki after every Alloy restart |
| Derived field `traceId` → Zipkin; Zipkin → Loki (`tracesToLogsV2`) | One click from an error line to the whole trace, and from a span to every log line of the trace (± 5 min: the relay and consumers log later) | Copy-paste the trace id → works, slower; Tempo instead of Zipkin → native links, one more migration |
| **No health check for Loki**; `wait_healthy` accepts a *running* container without one | The image is distroless: no shell, no wget, no health subcommand, so Docker can't probe it. CI's `obs-check` proves Loki works end to end (the e2e order's lines, found by trace id) | Own Loki image with a copied-in busybox → a 6th image to build and publish; an init container with busybox → it exits, and `wait_healthy` then waits forever |
| Alloy health check over bash's `/dev/tcp` | The Ubuntu image has bash but no wget/curl; `GET /-/ready` | No health check → like Loki, less signal |
| CI `obs-check`: trace id in Loki + label guard | A wrong field name or a new high-cardinality label "works" silently; the check fails the PR | Trust the config → found only when someone needs the logs |

## Measured
- Laptop (2026-12-14, Docker Desktop, Loki 3.7.11 + Alloy v1.22.1 + a test container logging ECS-style JSON and
  plain lines): JSON lines get `level`, plain lines pass without it; 3 containers → 5 streams; lookups by
  `correlationId` (JSON filter) and by `traceId` (line filter) return the lines; Loki 33 MiB, Alloy 75 MiB.
- Both image tags exist for linux/arm64 (the VM), checked by running them as arm64.
- CI (PR #50, fresh runner, 13 containers): all healthy 76 s after `up`; the e2e order's trace id found in Loki
  (order-service 8 lines, payment-service 7); labels only service/container/level. Loki 43 MiB, Alloy 47 MiB.
- VM (2026-12-14, `a2f45b9`, ~40 min after the deploy, quiet): all 13 containers up, Alloy healthy, Loki running;
  **Loki 56.7 MiB of 384, Alloy 70.0 MiB of 192**; host `used` 3.8 → **4.0 GiB**, `available` 7.8 → **7.7 GiB**,
  swap 812 KiB. So C1 costs ~127 MiB at rest.
- **Walkthrough on the VM (the step's "done when")**: an e2e order declined by the mock provider (order
  `e69a5781-…`). Explore → Loki `{service=~".+-service"} | json | correlationId="a9f56de5-…"` → **3 lines**, among them
  "Order e69a5781-… FAILED: PAYMENT_DECLINED"; its `traceId` link "Open trace in Zipkin" → the trace: **19 spans,
  4 services, 1.26 s** (gateway → order → catalog reserve → outbox → Kafka → payment, provider charge →
  payment.failed → order → order.failed → catalog release); the trace view's "Related logs" leads back to Loki.
  Screenshots: [log line with the trace link](../img/c1-log-line-trace-link.png),
  [logs and trace side by side](../img/c1-log-to-trace.png).
- Not every service writes a line with the trace id: the gateway and catalog logged none for the e2e order (the
  gateway's reactive threads have no MDC with `traceId`, decision 015; catalog logs nothing at INFO for a reserve).
  Their part is in the trace, not in the logs.
- **Found on the way:** after the deploy, Grafana didn't show the Loki datasource. Grafana reads its datasource
  files only at start, and the deploy doesn't recreate it. Loaded by hand (`POST
  /api/admin/provisioning/datasources/reload`), then fixed: `deploy.sh` reloads Grafana's datasources after every
  deploy (`reload_grafana_datasources` in `lib.sh`), like the Prometheus reload (decision 014).

## Consequences
- Two more containers: limits +576 MiB (Loki 384, Alloy 192) → ~6.8 GiB of limits on the 12 GiB VM (decision 011
  section 6).
- Logs older than 3 days are gone from Loki (compactor retention); `docker logs` still has what Docker keeps.
- `wait_healthy` now treats "running, no health check" as ready (only Loki today). It had to be merged and deployed
  before the Loki PR (separate PR #51): `deploy.sh` reads `lib.sh` before the checkout, so the deploy of the Loki
  merge would have run the old check and waited 600 s for a health status Loki never reports.
- A datasource change needs a reload of Grafana (done by `deploy.sh` since step C1's wrap-up); dashboards don't.
