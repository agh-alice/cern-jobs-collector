# shellcheck shell=bash
# For the scripts that talk to a cluster, after lib.sh. A KUBECONFIG of another project that happened to be in the environment
# was once used without a word. So each of them first says which cluster it talks to, and stops if what it expects is not
# there. Settings, from the Makefile: NAMESPACE, KUBECONFIG, CONTEXT, RELEASE, MLCLIENT, COLLECTOR, FETCHER, DB_...

kube() {
  kubectl ${CONTEXT:+--context="$CONTEXT"} --namespace="$NAMESPACE" "$@"
}

which_cluster() {
  [ -n "${NAMESPACE-}" ] || die "NAMESPACE= is not set: where the programs run"
  local context server
  context=${CONTEXT:-$(kubectl config current-context)} || die "there is no context: KUBECONFIG= or CONTEXT="
  server=$(kubectl config view --minify --context="$context" --output='jsonpath={.clusters[0].cluster.server}') ||
    die "there is no context '$context' in ${KUBECONFIG:-the usual kubeconfig}"
  [ -n "$server" ] || die "the context '$context' names no cluster"
  echo "Cluster $server, context $context, namespace $NAMESPACE (${KUBECONFIG:-the usual kubeconfig})"
}

# Whatever changes something wants to be told where: what happens to be in the environment is not enough.
cluster_was_given() {
  [ "${CLUSTER_GIVEN-}" = yes ] || die "this changes something: name the cluster on the command line, with KUBECONFIG= or CONTEXT="
}

# The Deployments that have the chart's labels for this part, one a line.
labelled() {
  kube get deployment --output=name \
    --selector="app.kubernetes.io/name=cern-jobs-collector,app.kubernetes.io/component=$1${RELEASE:+,app.kubernetes.io/instance=$RELEASE}"
}

# deployment PART: the name of its Deployment, which has to be there: what the setting says, or the one with the labels.
deployment() {
  local part=$1 setting=${1^^} name found
  name=${!setting-}
  if [ -n "$name" ]; then
    kube get deployment "$name" --output=name >/dev/null || die "no Deployment $name here. Is this the right cluster?"
    echo "$name"
    return
  fi
  found=$(labelled "$part") || die "the cluster does not say what runs there"
  case $(grep -c . <<<"$found") in
    0) die "no Deployment for '$part' here. Is this the right cluster? If it was not installed with the chart: $setting=<its name>" ;;
    1) echo "${found#*/}" ;;
    *) die "several Deployments for '$part' here: RELEASE= or $setting=<its name>" ;;
  esac
}

# The container that does the work of a part.
container() {
  case $1 in
    mlclient) echo client ;;
    collector | fetcher) echo "$1" ;;
    *) die "PART= is mlclient, collector or fetcher, not '$1'" ;;
  esac
}

# metrics PART WHERE: the page Prometheus reads, from deployment/<name> or pod/<name>. Its first line is a comment with the
# time in the pod: whoever computes how long ago something was must not go by a clock of another machine.
metrics() {
  local port
  case $1 in
    fetcher) port=9404 ;;
    collector) port=9405 ;;
    *) die "PART= is fetcher or collector: MLClient has no metrics" ;;
  esac
  # shellcheck disable=SC2016 # expanded in the pod
  kube exec "$2" --container="$(container "$1")" -- sh -c 'echo "# now $(date +%s)"; exec curl --silent --show-error --fail --max-time 10 "$1"' sh "http://127.0.0.1:$port/metrics"
}

# ask FILE [ARGUMENT...]: what the database answers to the SQL in it, fields separated by |; the arguments go to psql, as
# --set=name=value for the SQL's variables. It is asked in the container `watch` of MLClient, which has psql and the login;
# without MLClient in the container `ask` of the fetcher's pod; or, with DB_POD=, in a pod of the database. Read only, and
# not for ever: the tables are large, and they are written all the time.
ask() {
  local where=(--namespace="$NAMESPACE") part=mlclient holds=watch found one
  if [ -n "${DB_POD-}" ]; then
    where=(--namespace="${DB_NAMESPACE:-$NAMESPACE}" "$DB_POD" --container="${DB_CONTAINER:-postgres}")
  else
    if [ -z "${MLCLIENT-}" ]; then
      found=$(labelled mlclient) || die "the cluster does not say what runs there"
      if [ -z "$found" ]; then part=fetcher holds=ask; fi
    fi
    one=$(deployment "$part") || die "the database is asked from MLClient's pod, or without MLClient from the fetcher's. Without either: DB_POD=, DB_NAMESPACE= and DB_NAME="
    where+=("deployment/$one" --container="$holds")
  fi
  kubectl ${CONTEXT:+--context="$CONTEXT"} exec --stdin "${where[@]}" -- \
    env "PGOPTIONS=-c statement_timeout=${DB_TIMEOUT:-120s} -c default_transaction_read_only=on" \
    psql --no-psqlrc --quiet --tuples-only --no-align --set=ON_ERROR_STOP=1 ${DB_NAME:+--dbname="$DB_NAME"} "${@:2}" --file=- <"$1"
}

# programs: finds out which of the three are here and fills `deployments`, by part. One that has neither a setting nor a Deployment
# with the labels is switched off.
declare -A deployments=()
programs() {
  local part setting found
  for part in mlclient collector fetcher; do
    setting=${part^^}
    found=$(labelled "$part") || die "the cluster does not say what runs there"
    if [ -z "${!setting-}" ] && [ -z "$found" ]; then continue; fi
    deployments[$part]=$(deployment "$part") || exit 1
  done
  [ ${#deployments[@]} -gt 0 ] || die "none of the programs is here. Is this the right cluster? If they were not installed with the chart: MLCLIENT=, COLLECTOR= and FETCHER= are their names"
}

# value NAME: that number from the variable `page`. One that is not there is no good news: then this script and the program do
# not know the same names any more.
page=
value() {
  awk -v name="$1" '$1 == name {print $2; found = 1} END {exit !found}' <<<"$page" || die "there is no metric $1"
}

# What is not as it should be. Collected, not thrown at once: whoever asks for the status wants to see all of it.
problems=()
problem() {
  problems+=("$*")
}

verdict() {
  if [ ${#problems[@]} = 0 ]; then
    echo "All is well."
    return
  fi
  echo "NOT WELL:"
  printf '  %s\n' "${problems[@]}"
  exit 1
}

# above A B: whether A > B, for numbers with a decimal point
above() {
  awk -v a="$1" -v b="$2" 'BEGIN {exit !(a + 0 > b + 0)}'
}
