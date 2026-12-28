#!/usr/bin/env bash
# The text of one job's trace as trace_text has it, on standard output: the database has it packed with a dictionary, so it is
# unpacked, and its md5 checked, by the fetcher's own program in its container. It holds names and paths: keep it to yourself.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
[[ ${JOB-} =~ ^[0-9]{1,18}$ ]] || die "JOB= is the number of a job"
which_cluster >&2 # the text alone goes to standard output
name=$(deployment fetcher)
# shellcheck disable=SC2016 # expanded in the pod
kube exec "deployment/$name" --container=fetcher -- sh -c 'cd /app && exec java -Xmx64m -Dfile.encoding=UTF-8 -cp "fetcher:bin$(printf ":%s" lib/*.jar)" TextTool read "$1"' sh "$JOB"
