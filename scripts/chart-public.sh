#!/usr/bin/env bash
# Whether anybody can fetch the chart without a login. If not, whoever depends on it can render nothing at all.
#
#   scripts/chart-public.sh oci://ghcr.io/.../cern-jobs-collector 1.2.3
set -euo pipefail
. "$(dirname "$0")/lib.sh"
chart=${1:?usage: scripts/chart-public.sh CHART VERSION}
version=${2:?usage: scripts/chart-public.sh CHART VERSION}
nobody=$(mktemp -d) # an empty configuration of Helm and of Docker, whose login Helm would use: no login
trap 'rm -rf "$nobody"' EXIT
HELM_REGISTRY_CONFIG=$nobody/none HELM_CACHE_HOME=$nobody DOCKER_CONFIG=$nobody helm show chart "$chart" --version "$version" ||
  die "$chart $version cannot be fetched without a login, or is not there. On GitHub: the package, its settings, visibility"
echo "Anybody can fetch $chart $version"
