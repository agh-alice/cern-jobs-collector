#!/usr/bin/env bash
# Whether the image starts as the chart starts it: another user, nothing writable but its state directory, and here no
# network either. Without a database it must say so, and ask nothing.
#
#   tests/image_starts.sh IMAGE
set -euo pipefail
image=${1:?usage: tests/image_starts.sh IMAGE}
# shellcheck disable=SC2016 # expanded by the shell in the container
said=$(docker run --rm --pull never --network none --read-only --user 65534:65534 --tmpfs /run/fetcher:uid=65534 \
  -e MAX_REQUESTS_PER_SECOND=1 -e MAX_CONNECTIONS=1 -e JALIEN_SERVER=127.0.0.1:1 -e METRICS_PORT=9404 \
  -e POSTGRES_HOST=127.0.0.1 -e POSTGRES_PORT=1 -e POSTGRES_DB=x -e POSTGRES_USER=x -e POSTGRES_PASSWORD=x \
  -e STATE_DIR=/run/fetcher -e X509_USER_CERT=/run/fetcher/usercert.pem -e X509_USER_KEY=/run/fetcher/userkey.pem \
  "$image" sh -c 'set -e; umask 077; cd /run/fetcher
    openssl req -x509 -newkey rsa:2048 -days 1 -subj /CN=test -keyout userkey.pem -out usercert.pem -passout pass:test 2>/dev/null
    cd /app; echo test | timeout 20 java -Duser.home=/run/fetcher -Djava.io.tmpdir=/run/fetcher -classpath "fetcher:bin$(printf ":%s" lib/*.jar)" Fetcher || true' 2>&1)
echo "$said"
grep -q "no database, so no requests" <<<"$said" || { echo "it did not say that it has no database" >&2; exit 1; }
