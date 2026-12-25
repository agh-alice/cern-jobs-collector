# shellcheck shell=bash
# For the other scripts here: source "$(dirname "$0")/lib.sh"

die() {
  echo "${0##*/}: $*" >&2
  exit 1
}

# Whatever changes something outside this directory first says what it is going to do, then calls this. Never a
# question: a workflow has nobody to answer it. Not confirmed is a failure, so that nobody takes it for done.
confirmed() {
  [ "${CONFIRM-}" = yes ] && return
  echo "Nothing done. To do it, the same command with CONFIRM=yes" >&2
  exit 1
}
