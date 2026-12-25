#!/usr/bin/env bash
# CERN's counts of jobs by site, from the table job_counts or one of its views, as CSV with a header on standard output:
# SINCE= and UNTIL= (UTC without a zone), RESOLUTION=2m, 1h or 1d, SITE= (without it '(all jobs)', '*' for all). Only reads.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
# without SINCE= as far back as gives some hundred lines for one site
case ${RESOLUTION:-2m} in
  2m) counts=job_counts back='1 day' ;;
  1h) counts=job_counts_hourly back='7 days' ;;
  1d) counts=job_counts_daily back='90 days' ;;
  *) die "RESOLUTION= is 2m, 1h or 1d, not '$RESOLUTION'" ;;
esac
which_cluster >&2 # the CSV alone goes to standard output
ask "$(dirname "$0")/sql/counts.sql" --set=counts="$counts" --set=back="$back" --set=since="${SINCE-}" --set=until="${UNTIL-}" --set=site="${SITE:-(all jobs)}"
