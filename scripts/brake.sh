#!/usr/bin/env bash
# Stops the fetcher's questions to CERN at once, or lets them go on.
#
#   CONFIRM=yes scripts/brake.sh stop|go
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
what=${1:?usage: scripts/brake.sh stop|go}
cluster_was_given
which_cluster
name=$(deployment fetcher)
# shellcheck disable=SC2016 # expanded in the pod
case $what in
  stop)
    echo "Stops $name: no question leaves for CERN any more. What is under way is still written."
    confirmed
    kube exec "deployment/$name" --container=fetcher -- sh -c 'touch "$STATE_DIR/stop" && test -e "$STATE_DIR/stop"'
    echo "Stopped. This lasts until: make fetcher-go. A restart of the container does not end it, a NEW POD DOES: if it is to"
    echo "last, set fetcher.maxRequestsPerSecond to 0 and fetcher.nobodyAsks to true as well. After a day job details are lost."
    ;;
  go)
    echo "Lets $name ask CERN again. It begins slowly and goes up by itself."
    confirmed
    kube exec "deployment/$name" --container=fetcher -- sh -c 'rm -f "$STATE_DIR/stop" && test ! -e "$STATE_DIR/stop"'
    echo "It asks again."
    ;;
  *) die "stop or go, not '$what'" ;;
esac
