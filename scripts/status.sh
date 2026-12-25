#!/usr/bin/env bash
# Whether the programs do their work: by the rows in the database, not by their own word (a dead collector once reported "queue 0,
# 0 ms"), and then what the fetcher says of its speed. Fails if something is not well.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
which_cluster

programs

echo
for part in mlclient collector fetcher; do
  one=${deployments[$part]-}
  [ -n "$one" ] || continue
  replicas=$(kube get deployment "$one" --output='jsonpath={.spec.replicas}|{.status.readyReplicas}')
  want=${replicas%|*} ready=${replicas#*|}
  echo "$one: ${ready:-0} of $want pods ready"
  [ "${ready:-0}" = "$want" ] || problem "$one has ${ready:-0} of $want pods ready"
  kube get pods --selector="app=$one" --no-headers \
    --output='custom-columns=:metadata.name,:status.phase,:status.containerStatuses[*].restartCount,:status.startTime' | sed 's/^/  /'
done

if [ -n "${deployments[mlclient]-}" ]; then
  echo
  answer=$(ask "$(dirname "$0")/sql/newest.sql")
  IFS='|' read -r age heard <<<"$answer"
  echo "job_info: newest report ${age:-never} s ago; $heard jobs heard of in the last minute"
  if [ -z "$age" ] || above "$age" 60; then problem "nobody has written a report into job_info for ${age:-a long time} s: docs/operations/mlclient.md, section 6"; fi
fi

if [ -n "${deployments[collector]-}" ]; then
  echo
  answer=$(ask "$(dirname "$0")/sql/newest-change.sql")
  echo "job_status_changes: newest change ${answer:-never} s ago"
  if [ -z "$answer" ] || above "$answer" 120; then problem "nobody has written a change into job_status_changes for ${answer:-a long time} s: docs/operations/collector.md"; fi
fi

if [ -n "${deployments[fetcher]-}" ]; then
  echo
  page=$(metrics fetcher "${deployments[fetcher]}")
  # A number that is not there is no good news: then this script and the program do not know the same names any more.
  value() {
    awk -v name="job_details_$1" '$1 == name {print $2; found = 1} END {exit !found}' <<<"$page" || die "${deployments[fetcher]} has no metric job_details_$1"
  }
  limit=$(value limit_requests_per_second)
  allowed=$(value allowed_requests_per_second)
  echo "${deployments[fetcher]}: may ask $allowed times a second of at most $limit"
  for kind in jdl status trace; do
    waiting=$(value "jobs_waiting{kind=\"$kind\",backlog=\"false\"}")
    backlog=$(value "jobs_waiting{kind=\"$kind\",backlog=\"true\"}")
    oldest=$(value "oldest_unasked_seconds{kind=\"$kind\",backlog=\"false\"}")
    echo "  $kind: $waiting wait, $backlog more from before; the longest for $oldest s"
    if above "$oldest" 1200; then problem "jobs wait for more than 20 minutes for the first question about their $kind"; fi
  done
  # shellcheck disable=SC2016 # expanded in the pod
  brake=$(kube exec "deployment/${deployments[fetcher]}" --container=fetcher -- sh -c 'if [ -e "$STATE_DIR/stop" ]; then echo stopped; else echo free; fi')
  if [ "$brake" = stopped ]; then
    problem "somebody has stopped the fetcher: make fetcher-go"
  elif above "$limit" 0 && above "$(awk -v l="$limit" 'BEGIN {print l / 2}')" "$allowed"; then
    problem "the fetcher runs at less than half its speed. It has started a minute ago, or CERN is slow or failing, or the database is away: its log says which"
  fi
fi
echo
verdict
