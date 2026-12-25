#!/usr/bin/env bash
# Runs the tests of the job details fetcher and of the collector with an image's own Java and
# libraries, in a network namespace that has nothing but its own 127.0.0.1: whatever a
# test or the library tries, CERN cannot be reached.
#
#   tests/run.sh IMAGE [pytest arguments]
#
# IMAGE is a local image (make build), or a directory with an unpacked one. An image without
# a compiler, as the collector's, needs JDK_IMAGE=, one that has one. A directory with Java
# elsewhere than the large image's needs IMAGE_JAVA= and IMAGE_JDK=. Needs the packages of
# tests/requirements.txt (PostgreSQL comes with them) and openssl. `make test`,
# `make test-collector` and `make test-acceptance` see to that.
set -euo pipefail
image=${1:?usage: tests/run.sh IMAGE [pytest arguments]}
shift
here=$(cd "$(dirname "$0")" && pwd)

java_home() { docker image inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$1" | sed -n 's/^JAVA_HOME=//p'; }

if [ -d "$image" ]; then
  export COLLECTOR_ROOT=$image
else
  COLLECTOR_ROOT=$(mktemp -d)
  export COLLECTOR_ROOT
  containers=("$(docker create --pull never "$image")")
  trap 'docker rm "${containers[@]}" >/dev/null; rm -rf "$COLLECTOR_ROOT"' EXIT
  runtime=$(java_home "$image")
  mkdir -p "$COLLECTOR_ROOT$(dirname "$runtime")"
  docker cp -q "${containers[0]}:/app" "$COLLECTOR_ROOT/app"
  docker cp -q "${containers[0]}:$runtime" "$COLLECTOR_ROOT$runtime"
  export IMAGE_JAVA=$COLLECTOR_ROOT$runtime
  if [ -n "${JDK_IMAGE-}" ]; then
    containers+=("$(docker create --pull never "$JDK_IMAGE")")
    export IMAGE_JDK=$COLLECTOR_ROOT/jdk
    docker cp -q "${containers[1]}:$(java_home "$JDK_IMAGE")" "$IMAGE_JDK"
  fi
fi
tests=("$(command -v python3)" -m pytest "$here" "$@")
# shellcheck disable=SC2016 # expanded by the inner shell
inner='ip link set lo up; exec "$@"'
if [ "$(wc -l </proc/net/route)" -le 1 ] && ! grep -qv ' lo$' /proc/net/ipv6_route 2>/dev/null; then
  "${tests[@]}" # there is no way out of here already
elif unshare --user --map-root-user --net true 2>/dev/null; then
  # an ordinary user again inside: PostgreSQL refuses to run as root
  unshare --user --map-root-user --net sh -c "$inner" sh unshare --user --map-user="$(id -u)" "${tests[@]}"
elif [ "${GITHUB_ACTIONS-}" = true ]; then
  # Ubuntu's AppArmor forbids the above; the runner has sudo, which drops the environment.
  sudo unshare --net sh -c "$inner" sh sudo -u "$(id -un)" \
    env "PATH=$PATH" "COLLECTOR_ROOT=$COLLECTOR_ROOT" "IMAGE_JAVA=${IMAGE_JAVA-}" "IMAGE_JDK=${IMAGE_JDK-}" "RESULT=${RESULT-}" "REQUIRE_PROMTOOL=${REQUIRE_PROMTOOL-}" "LD_LIBRARY_PATH=${LD_LIBRARY_PATH-}" "${tests[@]}"
else
  echo "this user may not create a network namespace: run it on GitHub (.github/workflows/ci.yaml)" >&2
  exit 1
fi
