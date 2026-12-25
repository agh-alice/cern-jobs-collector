#!/usr/bin/env bash
# The log of one program: PART=mlclient, collector or fetcher; TAIL lines, and FOLLOW=yes to go on.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
container=$(container "${PART-}")
which_cluster
name=$(deployment "$PART")
follow=()
if [ "${FOLLOW-}" = yes ]; then follow=(--follow); fi
# by its label and not by the Deployment: that would show one pod only
kube logs --selector="app=$name" --container="$container" --prefix --tail="${TAIL:-50}" "${follow[@]}"
