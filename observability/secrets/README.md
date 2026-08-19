# Local secrets for the observability stack

Create the following three files locally before starting Docker Compose. They are intentionally ignored by Git and must contain one value only, without quotes or trailing explanatory text. The API and metrics values must be different.

```powershell
Set-Content -NoNewline observability/secrets/paicli_runtime_api_key 'replace-with-a-long-random-token'
Set-Content -NoNewline observability/secrets/paicli_runtime_metrics_key 'replace-with-a-different-read-only-scrape-token'
Set-Content -NoNewline observability/secrets/grafana_admin_password 'replace-with-a-strong-grafana-password'
```

`paicli_runtime_api_key` protects CodeHarness's Runtime control plane. `paicli_runtime_metrics_key` protects only `GET /metrics` and is the sole CodeHarness credential mounted in Prometheus. Prometheus receives that read-only scrape secret; Grafana never receives either CodeHarness secret.

`grafana_admin_password` is supplied to Grafana using `GF_SECURITY_ADMIN_PASSWORD__FILE`. Do not commit any of these files, copy them into images, or paste them into dashboards, alert rules, screenshots, or benchmark reports.
