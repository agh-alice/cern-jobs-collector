#!/usr/bin/env bash
# Restarts one program and waits until it runs again.
#
#   CONFIRM=yes scripts/restart.sh mlclient|collector|fetcher
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
part=${1:?usage: scripts/restart.sh mlclient|collector|fetcher}
container "$part" >/dev/null
cluster_was_given
which_cluster
name=$(deployment "$part")
case $part in
  mlclient) echo "Restarts $name. For a minute or two nobody writes job_info. Jobs that run on report again every two minutes; one that only runs in between is missed." ;;
  collector) echo "Restarts $name, one pod after the other. Changes that wait in memory because the database is away are lost." ;;
  fetcher) echo "Restarts $name. It loses nothing: it reads from the database what is missing. It asks nothing for the first 20 seconds." ;;
esac
confirmed
kube rollout restart "deployment/$name"
kube rollout status "deployment/$name" --timeout="${ROLLOUT_TIMEOUT:-10m}"
echo "It runs. Whether it works: make status, in a few minutes."
