#!/usr/bin/env bash
set -euo pipefail

export PROVIDER=lima
export STATE=.state-local
export OBSERVABILITY=no
if [[ "${1:-}" == run-tests ]]; then
  exec "$(dirname "$0")/../hetzner/run-tests.sh"
fi
exec "$(dirname "$0")/../hetzner/regions.sh" "$@"
