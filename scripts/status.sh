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

# Whether there is a pod to ask the database from: the fetcher's, or one of the database that was named.
can_ask() {
  [ -n "${DB_POD-}" ] || [ -n "${deployments[fetcher]-}" ]
}
if ! can_ask; then
  echo
  echo "The database is not looked at: there is no fetcher's pod to ask from. DB_POD= names one of the database."
fi

# job_info is written by MLClient, by the new collector with JOB_INFO=on, or both; the fetcher takes its work from it.
if can_ask && { [ -n "${deployments[mlclient]-}" ] || [ -n "${deployments[fetcher]-}" ]; }; then
  echo
  answer=$(ask "$(dirname "$0")/sql/newest.sql")
  IFS='|' read -r age heard <<<"$answer"
  echo "job_info: newest report ${age:-never} s ago; $heard jobs heard of in the last minute"
  runbook="docs/operations/collector.md"
  if [ -n "${deployments[mlclient]-}" ]; then runbook="docs/operations/mlclient.md, section 6"; fi
  if [ -z "$age" ] || above "$age" 60; then problem "nobody has written a report into job_info for ${age:-a long time} s: $runbook"; fi
fi

if [ -n "${deployments[collector]-}" ]; then
  echo
  if can_ask; then
    answer=$(ask "$(dirname "$0")/sql/newest-change.sql")
    echo "job_status_changes: newest change ${answer:-never} s ago"
    if [ -z "$answer" ] || above "$answer" 120; then problem "nobody has written a change into job_status_changes for ${answer:-a long time} s: docs/operations/collector.md"; fi
  fi

  # Each by itself: the rows look well as long as one of them hears. One that is only being created or taken away, as in every
  # rollout, is no fault then; one whose image cannot be fetched or that ends again and again is.
  pods=$(kube get pods --selector="app=${deployments[collector]}" --output='jsonpath={range .items[*]}{.metadata.name}|{.metadata.deletionTimestamp}|{.status.containerStatuses[*].state.waiting.reason}|{.status.containerStatuses[*].ready}|{.status.containerStatuses[*].restartCount}{"\n"}{end}')
  hears=0
  deaf=()
  starting=()
  while IFS='|' read -r pod ending reason ready restarts; do
    [ -n "$pod" ] || continue
    if [ -n "$ending" ]; then
      echo "  $pod: is ending"
      continue
    fi
    case $reason in
      ContainerCreating | PodInitializing)
        starting+=("$pod")
        echo "  $pod: is starting"
        continue
        ;;
      ?*)
        problem "$pod does not run: $reason"
        continue
        ;;
    esac
    if [ -z "$ready" ]; then
      problem "$pod has found no node yet"
      continue
    fi
    # </dev/null: or it could read the rest of the list of pods
    if ! page=$(metrics collector "pod/$pod" </dev/null); then
      if [ "$ready" = false ] && [ "$restarts" = 0 ]; then
        starting+=("$pod")
        echo "  $pod: is starting, and does not answer yet"
      else
        problem "$pod does not answer"
      fi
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
    echo "  $pod: $last; $waiting wait, the oldest for ${oldest%.*} s; $dropped dropped and $reconnects other proxies since its start"
    # Only there with JOB_INFO=on.
    owed=$(value jobs_collector_job_info_jobs_owed 2>/dev/null) || owed=0
    if above "$owed" 0; then problem "$pod cannot write job_info: $owed jobs wait for it. Its log says why; do not restart the pod"; fi
    if above "$silent" 120; then
      deaf+=("$pod has heard nothing for $silent s")
    elif above "$heard" 0; then
      hears=$((hears + 1))
    else
      starting+=("$pod")
    fi
    if above "$oldest" 300; then problem "$pod cannot write: changes have waited for ${oldest%.*} s. Look after the database, and do not restart the pod"; fi
  done <<<"$pods"
  if [ "$hears" = 0 ]; then
    for one in "${starting[@]}"; do problem "$one is only starting, and no other one hears"; done
  fi
  for one in "${deaf[@]}"; do
    if [ "$hears" -gt 0 ]; then problem "$one, while another one hears: delete that pod"; else problem "$one, and no other one hears: MonALISA is silent, or the way to it is closed"; fi
  done
fi

if [ -n "${deployments[fetcher]-}" ]; then
  echo
  page=$(metrics fetcher "deployment/${deployments[fetcher]}")
  limit=$(value job_details_limit_requests_per_second)
  allowed=$(value job_details_allowed_requests_per_second)
  # A version that knows no mean over a day has neither: its ceiling is its limit.
  mean=$(value job_details_mean_limit_requests_per_second 2>/dev/null) || mean=$limit
  ceiling=$(value job_details_ceiling_requests_per_second 2>/dev/null) || ceiling=$limit
  echo "${deployments[fetcher]}: may ask $allowed times a second of at most $limit"
  unwritable=$(value job_details_allowance_unwritable 2>/dev/null) || unwritable=0
  if above "$mean" 0 && above "$limit" "$mean"; then echo "  on average over a day at most $mean: $(value job_details_allowance_requests) left of what may go above that"; fi
  waits=0 # jobs, of all kinds
  for kind in jdl status trace; do
    waiting=$(value "job_details_jobs_waiting{kind=\"$kind\",backlog=\"false\"}")
    backlog=$(value "job_details_jobs_waiting{kind=\"$kind\",backlog=\"true\"}")
    oldest=$(value "job_details_oldest_unasked_seconds{kind=\"$kind\",backlog=\"false\"}")
    echo "  $kind: $waiting wait, $backlog more from before; the longest for $oldest s"
    waits=$((waits + waiting + backlog))
    if above "$oldest" 1200; then problem "jobs wait for more than 20 minutes for the first question about their $kind"; fi
  done
  # shellcheck disable=SC2016 # expanded in the pod
  brake=$(kube exec "deployment/${deployments[fetcher]}" --container=fetcher -- sh -c 'if [ -e "$STATE_DIR/stop" ]; then echo stopped; else echo free; fi')
  if [ "$brake" = stopped ]; then
    problem "somebody has stopped the fetcher: make fetcher-go"
  elif above "$unwritable" 0; then
    problem "the fetcher asks nothing: it cannot write down what is left of its allowance (its log says why, a full directory perhaps). The kubelet starts it anew after ten minutes of that"
  # Whether jobs wait or not: one that never got going knows of none.
  elif above "$ceiling" 0 && ! above "$allowed" 0; then
    problem "the fetcher asks nothing: somebody has stopped it (make fetcher-go), or it has no database: its log says which"
  # Only while jobs wait, as the alert JobDetailsSlowedDown: it goes faster again by the answers it gets, and with nothing to
  # ask there are none.
  elif above "$waits" 0 && above "$limit" 0 && above "$(awk -v c="$ceiling" 'BEGIN {print c / 2}')" "$allowed"; then
    problem "the fetcher runs at less than half its speed. It has started a minute ago, or CERN is slow or failing, or the database is away: its log says which"
  fi
fi
echo
verdict
