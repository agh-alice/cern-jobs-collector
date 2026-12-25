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

  # Each by itself: the rows look well as long as one of them hears.
  pods=$(kube get pods --selector="app=${deployments[collector]}" --output=name)
  hears=0
  deaf=()
  for pod in $pods; do
    if ! page=$(metrics collector "$pod"); then
      problem "${pod#pod/} does not answer"
      continue
    fi
    now=$(awk '/^# now / {print $3; exit}' <<<"$page")
    heard=$(value jobs_collector_last_change_timestamp_seconds)
    started=$(value jobs_collector_start_timestamp_seconds)
    waiting=$(value jobs_collector_changes_waiting)
    oldest=$(value jobs_collector_oldest_waiting_seconds)
    dropped=$(value jobs_collector_changes_dropped_total)
    reconnects=$(value jobs_collector_reconnects_total)
    # one that has just started and heard nothing yet is silent since its start, not since 1970
    silent=$(awk -v now="$now" -v heard="$heard" -v started="$started" 'BEGIN {printf "%d", now - (heard > started ? heard : started)}')
    if above "$heard" 0; then last="last change heard $silent s ago"; else last="no change heard since its start $silent s ago"; fi
    echo "  ${pod#pod/}: $last; $waiting wait, the oldest for ${oldest%.*} s; $dropped dropped and $reconnects other proxies since its start"
    if above "$silent" 120; then deaf+=("${pod#pod/} has heard nothing for $silent s"); else hears=$((hears + 1)); fi
    if above "$oldest" 300; then problem "${pod#pod/} cannot write: changes have waited for ${oldest%.*} s. Look after the database, and do not restart the pod"; fi
  done
  for one in "${deaf[@]}"; do
    if [ "$hears" -gt 0 ]; then problem "$one, while another one hears: delete that pod"; else problem "$one, and no other one hears: MonALISA is silent, or the way to it is closed"; fi
  done
fi

if [ -n "${deployments[fetcher]-}" ]; then
  echo
  page=$(metrics fetcher "deployment/${deployments[fetcher]}")
  limit=$(value job_details_limit_requests_per_second)
  allowed=$(value job_details_allowed_requests_per_second)
  echo "${deployments[fetcher]}: may ask $allowed times a second of at most $limit"
  for kind in jdl status trace; do
    waiting=$(value "job_details_jobs_waiting{kind=\"$kind\",backlog=\"false\"}")
    backlog=$(value "job_details_jobs_waiting{kind=\"$kind\",backlog=\"true\"}")
    oldest=$(value "job_details_oldest_unasked_seconds{kind=\"$kind\",backlog=\"false\"}")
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
