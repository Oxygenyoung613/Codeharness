# CodeHarness Observability

This directory contains the Prometheus/Grafana assets for the reliable-workflow runtime. CodeHarness exposes authenticated Prometheus text metrics at `GET /metrics`; Prometheus stores and evaluates them, and Grafana renders the provisioned dashboard.

The dashboard is a live operational view. Historical benchmark figures remain in [`../benchmarks/results/benchmark-2026-08.md`](../benchmarks/results/benchmark-2026-08.md), not in the dashboard.

## Metric semantics

The dashboard deliberately distinguishes workflow **submissions** from terminal outcomes. Its provisioned panels use the fixed `paicli-prometheus` data-source UID, so provisioning does not rely on an import-time template variable.

| Metric / panel | Meaning |
| --- | --- |
| `paicli_workflow_total` / Workflow submissions | A workflow run was durably created. It is not completion throughput. |
| `paicli_workflow_duration_seconds_count` / Terminal throughput | A workflow reached `succeeded`, `failed`, or `canceled`. |
| Terminal success ratio | `succeeded terminal outcomes / all terminal outcomes` in the same Prometheus window. It never uses submission count as the denominator. |
| Workflow P95/P99 | Histogram quantiles over terminal workflow duration. |
| Gate, validation, recovery, SQLite, LLM panels | Low-cardinality process counters/timers. Run IDs, step IDs, raw error text, and artifacts are intentionally not labels. |

An idle process has no workflow samples. Empty workflow panels mean “no matching metric samples in this time range”, not a successful workflow run.

## One-command Docker Compose demo

Prerequisites: Docker Compose v2 and a CodeHarness build that supports `PAICLI_RUNTIME_BIND_ADDRESS=0.0.0.0`. The Compose profile does not configure an LLM credential; the Runtime must therefore start in its documented degraded mode so `/metrics`, health, and read-only workflow endpoints remain available.

1. Create local secret files as documented in [`secrets/README.md`](secrets/README.md).
2. From `paicli-main`, start the stack:

   ```powershell
   docker compose -f observability/docker-compose.yml up --build -d
   ```

3. Verify the end-to-end scrape target:

   ```powershell
   Invoke-WebRequest http://127.0.0.1:9090/api/v1/targets
   ```

   The `paicli` target must report `health: "up"` after the first scrape interval.

4. Open Grafana at `http://127.0.0.1:3000`, sign in as `admin`, and use the password from `observability/secrets/grafana_admin_password`. The **CodeHarness / CodeHarness Reliable Workflow — Terminal Outcomes** dashboard is provisioned automatically.

The Compose topology is intentionally self-contained:

```text
CodeHarness container -- authenticated /metrics --> Prometheus container --> Grafana container
```

CodeHarness does not publish its Runtime API port to the host in this profile. The container health check deliberately calls authenticated `/health/live`; it validates process/API reachability, not workflow readiness. Prometheus receives only the separate metrics credential. Expose the control plane only behind an explicit API gateway/TLS policy; Grafana has no access to either CodeHarness key.

Stop the stack while preserving its named volumes:

```powershell
docker compose -f observability/docker-compose.yml down
```

To remove the local Prometheus, Grafana, and runtime data volumes as well:

```powershell
docker compose -f observability/docker-compose.yml down -v
```

## Host-native development topology

For local development without Docker, start CodeHarness and run Prometheus on the same host:

```powershell
$env:PAICLI_RUNTIME_API_KEY = 'replace-with-a-local-secret'
$env:PAICLI_RUNTIME_METRICS_KEY = 'replace-with-a-different-scrape-secret'
java -jar target/paicli-1.0-SNAPSHOT.jar serve --http --port 8080
```

Use a copy of [`prometheus.yml`](prometheus.yml) whose target is `127.0.0.1:8080` (not `paicli:8080`) and whose `credentials_file` points to a local file containing the same API key. The committed configuration targets the Compose service name by design.

Verify the endpoint directly:

```powershell
Invoke-WebRequest http://127.0.0.1:8080/metrics `
  -Headers @{ Authorization = "Bearer $env:PAICLI_RUNTIME_METRICS_KEY" }
```

`/metrics` accepts `PAICLI_RUNTIME_METRICS_KEY` via either `Authorization: Bearer <key>` or `X-PaiCLI-API-Key: <key>`. It is intentionally read-protected and distinct from the Runtime control-plane key. Prometheus receives only this read-only scrape secret; do not put real values in `prometheus.yml`, dashboard JSON, alert rules, source code, or screenshots.

## Provisioning and alerts

- `grafana/provisioning/datasources/prometheus.yml` provisions the internal Prometheus data source.
- `grafana/provisioning/dashboards/provider.yml` provisions the dashboard file without manual import.
- `rules/paicli-workflow-alerts.yml` contains target-down, terminal failure ratio, P95/P99 latency, Gate intervention, recovery failure, SQLite BUSY retry, and LLM error/timeout alerts.

The Compose stack evaluates rules in Prometheus. It does not include Alertmanager or a notification integration; configure a receiver before treating alerts as a paging policy.

## Validation

Run these checks before shipping an observability change:

```powershell
docker compose -f observability/docker-compose.yml config
docker run --rm -v "${PWD}/observability:/work:ro" prom/prometheus:v3.8.0 `
  promtool check config /work/prometheus.yml
docker run --rm -v "${PWD}/observability:/work:ro" prom/prometheus:v3.8.0 `
  promtool check rules /work/rules/paicli-workflow-alerts.yml
```

The `promtool check config` command validates the Compose-targeted configuration. It may warn or fail locally if the secret file has not been created first; create the files described in `secrets/README.md` before running it.
