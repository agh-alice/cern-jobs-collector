#!/usr/bin/env bash
# What Prometheus gets from one program: PART=fetcher or collector.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
which_cluster >&2 # the page alone goes to standard output
name=$(deployment "${PART:?PART= is fetcher or collector}")
metrics "$PART" "deployment/$name"
