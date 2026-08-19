#!/bin/sh
set -eu

secret_file=/run/secrets/paicli_runtime_api_key
if [ ! -r "$secret_file" ]; then
  echo "CodeHarness Runtime API secret is missing: $secret_file" >&2
  exit 1
fi

PAICLI_RUNTIME_API_KEY=$(cat "$secret_file")
export PAICLI_RUNTIME_API_KEY

metrics_secret_file=/run/secrets/paicli_runtime_metrics_key
if [ ! -r "$metrics_secret_file" ]; then
  echo "CodeHarness Runtime metrics secret is missing: $metrics_secret_file" >&2
  exit 1
fi
PAICLI_RUNTIME_METRICS_KEY=$(cat "$metrics_secret_file")
if [ "$PAICLI_RUNTIME_API_KEY" = "$PAICLI_RUNTIME_METRICS_KEY" ]; then
  echo "CodeHarness Runtime API and metrics secrets must be distinct" >&2
  exit 1
fi
export PAICLI_RUNTIME_METRICS_KEY

exec java -jar /opt/paicli/paicli.jar "$@"
