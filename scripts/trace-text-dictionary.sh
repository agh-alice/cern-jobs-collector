#!/usr/bin/env bash
# A new dictionary for trace_text (docs/decisions/0013), made of the texts of the traces that the fetcher reads while this
# runs, masked, and written into trace_text_dictionary with the next number. The fetcher packs with it from within a minute.
# A second program in the fetcher's container: it asks CERN nothing, writes no text anywhere, and prints counts only. With
# DRY=1 it goes the same way to the end and writes nothing: what it saw of the texts and what it would have made. It ends when
# its input does: Ctrl-C here, or a connection that is lost, ends it in the pod, too, and only one runs at a time.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
texts=${TEXTS:-2000}
minutes=${MINUTES:-30}
[[ $texts =~ ^[0-9]{3,5}$ ]] || die "TEXTS= is a number, 100 at least"
[[ $minutes =~ ^[0-9]{1,3}$ ]] || die "MINUTES= is a number"
dry=${DRY-}
# nothing else: whoever means a dry run must not get a dictionary for a word that was not understood
[[ $dry =~ ^1?$ ]] || die "DRY= is 1 or nothing"
cluster_was_given
which_cluster
name=$(deployment fetcher)
if [ -n "$dry" ]; then
  echo "Tries a dictionary for the texts of the traces in deployment/$name, of $texts of them, for $minutes minutes at most, and writes nothing"
else
  echo "Makes a new dictionary for the texts of the traces in deployment/$name, of $texts of them, for $minutes minutes at most"
  confirmed
fi
# an input that stays open as long as this script runs, whatever the script's own is
coproc INPUT { exec sleep $((minutes * 60 + 3600)); }
trap 'kill "$INPUT_PID" 2>/dev/null || true' EXIT
# shellcheck disable=SC2016 # expanded in the pod
kube exec --stdin "deployment/$name" --container=fetcher -- sh -c 'cd /app && exec java -Xmx400m -Dfile.encoding=UTF-8 -cp "fetcher:bin$(printf ":%s" lib/*.jar)" TextTool dictionary "$@"' sh "$texts" "$minutes" ${dry:+dry} <&"${INPUT[0]}"
