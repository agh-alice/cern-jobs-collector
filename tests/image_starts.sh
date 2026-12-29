#!/usr/bin/env bash
# Whether the image starts as the chart starts it: another user, nothing writable but its state directory, and here no
# network either. Without a database it must say so, and ask nothing. Once without paths, and once with an endpoint for them
# that nobody listens on: then the libraries of OpenTelemetry have to be there and load.
#
#   tests/image_starts.sh IMAGE
set -euo pipefail
image=${1:?usage: tests/image_starts.sh IMAGE}
# $1: the endpoint for the paths, or empty
start() {
# shellcheck disable=SC2016 # expanded by the shell in the container
docker run --rm --pull never --network none --read-only --user 65534:65534 --tmpfs /run/fetcher:uid=65534 \
  -e OTEL_EXPORTER_OTLP_ENDPOINT="$1" -e MAX_REQUESTS_PER_SECOND=1 -e MAX_CONNECTIONS=1 -e JALIEN_SERVER=127.0.0.1:1 -e METRICS_PORT=9404 \
  -e POSTGRES_HOST=127.0.0.1 -e POSTGRES_PORT=1 -e POSTGRES_DB=x -e POSTGRES_USER=x -e POSTGRES_PASSWORD=x \
  -e STATE_DIR=/run/fetcher -e X509_USER_CERT=/run/fetcher/usercert.pem -e X509_USER_KEY=/run/fetcher/userkey.pem \
  "$image" sh -c 'set -e; umask 077; cd /run/fetcher
    openssl req -x509 -newkey rsa:2048 -days 1 -subj /CN=test -keyout userkey.pem -out usercert.pem -passout pass:test 2>/dev/null
    cd /app; echo test | timeout 20 java -Duser.home=/run/fetcher -Djava.io.tmpdir=/run/fetcher -classpath "fetcher:bin$(printf ":%s" lib/*.jar):otel/*" Fetcher || true' 2>&1
}
for endpoint in "" http://127.0.0.1:1; do
  said=$(start "$endpoint")
  echo "$said"
  grep -q "no database, so no requests" <<<"$said" || { echo "it did not say that it has no database" >&2; exit 1; }
done
grep -q "paths are on" <<<"$said" || { echo "with an endpoint it did not say that paths are on" >&2; exit 1; }
