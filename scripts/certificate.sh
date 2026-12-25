#!/usr/bin/env bash
# How long the Grid certificate is valid, and whether the programs already use the one that is in the Secret: they read it only
# when they start. It is looked at inside the pods; neither it nor the name in it leaves them.
#
#   scripts/certificate.sh           in the cluster
#   FILE=usercert.pem scripts/certificate.sh      a file, before it goes into the Secret
#
# Fails if it ends within DAYS (30).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
. "$(dirname "$0")/cluster.sh"
days=${DAYS:-30}
if [ -n "${FILE-}" ]; then
  end=$(openssl x509 -in "$FILE" -noout -enddate) || die "$FILE is no PEM certificate"
  echo "$FILE is valid until ${end#notAfter=}"
  openssl x509 -in "$FILE" -noout -checkend $((days * 86400)) >/dev/null || problem "that is less than $days days"
  verdict
  exit
fi
which_cluster
programs
echo

# look PART SECRET'S-FILE COPY: the first is what the Secret holds, the second what the program has read when it started
look() {
  local one=${deployments[$1]-} said left end used
  [ -n "$one" ] || return 0
  # shellcheck disable=SC2016 # expanded in the pod
  said=$(kube exec "deployment/$one" --container="$(container "$1")" -- sh -c '
    end=$(openssl x509 -in "$1" -noout -enddate) || exit 1
    end=${end#notAfter=}
    if cmp -s "$1" "$2"; then used=this; else used=another; fi
    echo "$(( ($(date -d "$end" +%s) - $(date +%s)) / 86400 ))|$end|$used"' sh "$2" "$3") || die "cannot read the certificate in $one"
  IFS='|' read -r left end used <<<"$said"
  echo "$one: the certificate in its Secret is valid for $left more days, until $end"
  if above "$((days + 1))" "$left"; then problem "the certificate ends in $left days: docs/operations/mlclient.md, section 4"; fi
  if [ "$used" != this ]; then problem "$one still uses the certificate from before: make $1-restart"; fi
}
look mlclient /root/certs/usercert.pem /root/.globus/usercert.pem
look fetcher /grid/usercert.pem /run/fetcher/usercert.pem
echo
verdict
