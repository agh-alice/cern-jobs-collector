#!/usr/bin/env bash
# Whether the image starts the new collector with the chart's command line: another user, nothing writable but /tmp, and
# here no network either. Without a database it must say so, and SIGTERM must end it well. MONALISA_LOOKUP=none: it
# subscribes to nothing, and the client of MonALISA's library is not started. Once without paths, and once with an endpoint
# for them that nobody listens on: then the libraries of OpenTelemetry have to be there and load.
#
#   tests/collector_image_starts.sh IMAGE
set -euo pipefail
image=${1:?usage: tests/collector_image_starts.sh IMAGE}
# $1: the endpoint for the paths, or empty
start() {
# shellcheck disable=SC2016 # expanded by the shell in the container
docker run --rm --pull never --network none --read-only --user 65534:65534 --tmpfs /tmp:uid=65534 -e OTEL_EXPORTER_OTLP_ENDPOINT="$1" \
  -e STATE_DIR=/tmp -e MONALISA_LOOKUP=none -e POSTGRES_HOST=127.0.0.1 -e POSTGRES_PORT=1 -e POSTGRES_DB=x -e POSTGRES_USER=x -e POSTGRES_PASSWORD=x \
  "$image" sh -c 'cd /app; timeout --preserve-status 15 java -XX:MaxRAMPercentage=70 -Djava.io.tmpdir=/tmp -Duser.home=/tmp -Djava.security.policy=conf/policy.all \
    -classpath "fetcher:bin$(printf ":%s" lib/*.jar):otel/*:jini/*" JobsCollector; echo "exit code $?"' 2>&1
}
for endpoint in "" http://127.0.0.1:1; do
  said=$(start "$endpoint")
  echo "$said"
  for expected in "the database takes no rows" "everything received is written: ending" "exit code 0"; do
    grep -q "$expected" <<<"$said" || { echo "with the endpoint '$endpoint' it did not say: $expected" >&2; exit 1; }
  done
done
grep -q "paths are on" <<<"$said" || { echo "with an endpoint it did not say that paths are on" >&2; exit 1; }
