#!/usr/bin/env bash
# Whether the jobs are complete, by what is in the database. Fails if less than MINIMUM percent of those that fell silent in
# the last hour have what they should have, or if a submit time cannot be right. It also says how many jobs the fetcher has
# stopped asking about without an end, which computing elements have no site's name, how many of the traces have their
# row of trace_usage and their text in trace_text, whether a new dictionary for those texts is due, and how many of the jobs
# that ended have each value of CERN's queue that comes with a status.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
minimum=${MINIMUM:-95}
which_cluster
echo "Asks the database, for at most ${DB_TIMEOUT:-120s} a question"
answer=$(ask "$(dirname "$0")/sql/complete.sql")
IFS='|' read -r jobs jdl status submitted running trace <<<"$answer"
[ -n "$jobs" ] || die "the database gave no answer"
echo
echo "Of $jobs jobs whose last report is 7 to 60 minutes old:"
if [ "$jobs" = 0 ]; then
  problem "no job has fallen silent in the last hour: nobody writes reports"
else
  line() {
    printf '  %6s %%  %s\n' "${1:--}" "$2"
    if [ -n "$1" ] && above "$minimum" "$1"; then problem "only $1% $2, less than $minimum%"; fi
  }
  line "$jdl" "have their description"
  line "$status" "have a status"
  line "$submitted" "have the time when they were submitted"
  printf '  %6s %%  %s\n' "$running" "still run, and have no trace yet"
  line "$trace" "of those that ended have their trace"
fi
answer=$(ask "$(dirname "$0")/sql/earlier-run.sql")
IFS='|' read -r finished earlier <<<"$answer"
echo "Of ${finished:-?} DONE jobs of the last day with a trace, ${earlier:--} % have one that ended more than an hour before their last report"
there=$(ask "$(dirname "$0")/sql/usage-table.sql")
if [ "$there" = t ]; then
  answer=$(ask "$(dirname "$0")/sql/usage.sql")
  IFS='|' read -r traces followed empty <<<"$answer"
  echo "Of ${traces:-?} traces read in the last day, ${followed:--} % have their row in trace_usage; ${empty:--} % of those rows hold no line"
else
  echo "There is no table trace_usage here: the fetcher that makes it has not started yet, or is older"
fi
there=$(ask "$(dirname "$0")/sql/text-table.sql")
if [ "$there" = t ]; then
  answer=$(ask "$(dirname "$0")/sql/text.sql")
  IFS='|' read -r traces texted dictionary packed made <<<"$answer"
  if [ -z "$dictionary" ]; then
    echo "trace_text has no dictionary yet, so no text is kept: make trace-text-dictionary makes one"
  else
    due=
    # a quarter more says that CERN's texts have changed since the dictionary was made
    if [ -n "$packed" ] && [ -n "$made" ] && above "$packed" "$((made + made / 4))"; then due=": a new dictionary is due"; fi
    echo "Of ${traces:-?} traces read in the last day, ${texted:--} % have their text; packed with dictionary $dictionary one takes ${packed:--} bytes in the mean, ${made:--} when that was made$due"
  fi
fi
there=$(ask "$(dirname "$0")/sql/queue-columns.sql")
if [ "$there" = t ]; then
  answer=$(ask "$(dirname "$0")/sql/queue-values.sql")
  IFS='|' read -r ended written resubmitted failed priority price <<<"$answer"
  echo "Of ${ended:-?} jobs of the last day that ended, ${written:--} % have had a status written with what CERN's queue says of them. Of all: ${resubmitted:--} % resubmitted, ${failed:--} % with an error code, ${priority:--} % with a priority, ${price:--} % with a price"
else
  echo "job_info has no columns here for what CERN's queue says of a job: the fetcher that adds them has not started yet, or is older"
fi
gone=$(ask "$(dirname "$0")/sql/without-end.sql")
echo "Jobs whose last report is 1 to 2 days old and that have no end, so that nobody asks about them any more: ${gone:-?}"
unnamed=$(ask "$(dirname "$0")/sql/unnamed-sites.sql")
echo "Jobs of the last day whose trace names a computing element that site_names does not have, so that job_info.site is NULL: $(awk -F'|' '{n += $2} END {print n + 0}' <<<"$unnamed")"
awk -F'|' 'NF > 1 {printf "  %6d  %s\n", $2, $1}' <<<"$unnamed"
wrong=$(ask "$(dirname "$0")/sql/submitted.sql")
echo "Submit times that cannot be, in the last hour: ${wrong:-?}"
[ "$wrong" = 0 ] || problem "${wrong:-?} jobs were submitted after they started, or months before: has CERN changed the unit?"
echo
verdict
