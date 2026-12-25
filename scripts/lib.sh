# shellcheck shell=bash
# For the other scripts here: source "$(dirname "$0")/lib.sh"

die() {
  echo "${0##*/}: $*" >&2
  exit 1
}

if ((BASH_VERSINFO[0] * 100 + BASH_VERSINFO[1] < 404)); then
  die "needs bash 4.4 or newer, this is $BASH_VERSION (macOS has 3.2: brew install bash)"
fi

# Whatever changes something outside this directory first says what it is going to do, then calls this. Never a
# question: a workflow has nobody to answer it. Not confirmed is a failure, so that nobody takes it for done.
confirmed() {
  [ "${CONFIRM-}" = yes ] && return
  echo "Nothing done. To do it, the same command with CONFIRM=yes" >&2
  exit 1
}

# says_missing ERROR: whether a registry has answered that it has no such thing. "denied" is what GitHub's says about a
# package that nobody has ever pushed. Everything else, such as no way to the registry, is no answer.
says_missing() {
  grep -qiE 'not found|manifest unknown|name unknown|denied' <<<"$1"
}
