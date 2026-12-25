#!/usr/bin/env bash
# The numbers of the jobs whose row in trace may be of an earlier run of the job, one a line on standard output: see
# sql/traces-out-of-date.sql. Only reads.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
which_cluster >&2 # the numbers alone go to standard output
ask "$(dirname "$0")/sql/traces-out-of-date.sql"
