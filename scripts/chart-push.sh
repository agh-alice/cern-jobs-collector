#!/usr/bin/env bash
# Pushes the package that `make chart-package` has made into an OCI registry. Helm adds the chart's name to the address and
# takes its version as the tag, so it must not go beside the image: that has the same name.
#
#   CHART_REPOSITORY=oci://ghcr.io/... CONFIRM=yes scripts/chart-push.sh PACKAGE
#
# Needs a login: helm registry login ghcr.io (a token that may write packages; in a workflow, GITHUB_TOKEN).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
package=${1:?usage: scripts/chart-push.sh PACKAGE}
[[ ${CHART_REPOSITORY-} == oci://?* ]] || die "CHART_REPOSITORY= has to begin with oci://, not: '${CHART_REPOSITORY-}'"
[ -f "$package" ] || die "no $package here: make chart-package"
cd "$(dirname "$0")/.."
[ -z "$(git status --porcelain -- charts)" ] || die "charts/ has changes that are in no commit"
echo "Pushes ${package##*/} into $CHART_REPOSITORY"
confirmed
helm push "$package" "$CHART_REPOSITORY"
