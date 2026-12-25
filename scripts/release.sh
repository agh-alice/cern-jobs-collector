#!/usr/bin/env bash
# Releases the commit that is checked out: images and chart into the registry, then the tag on GitHub. The tag comes last:
# if something fails on the way, the same command can simply be given again. What is there already with the same content is
# left as it is.
#
#   VERSION=1.2.3 IMAGE=... REPOSITORY=... CHART_REPOSITORY=oci://... CONFIRM=yes scripts/release.sh
#
# Needs both logins (push.sh, chart-push.sh) and the right to push tags.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
: "${IMAGE:?}" "${REPOSITORY:?}" "${CHART_REPOSITORY:?}"
cd "$(dirname "$0")/.."
[[ ${VERSION-} =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ ]] || die "VERSION= has to be a version such as 1.2.3, not: '${VERSION-}'"
chart=charts/cern-jobs-collector
for line in "version: $VERSION" "appVersion: \"$VERSION\""; do
  grep -qxF "$line" "$chart/Chart.yaml" || die "$chart/Chart.yaml does not say '$line': change version and appVersion there, and merge that first"
done
[ -z "$(git status --porcelain)" ] || die "there are changes that are in no commit"
git fetch --quiet origin main
commit=$(git rev-parse HEAD)
git merge-base --is-ancestor "$commit" FETCH_HEAD || die "$commit is not on main on GitHub"
found=0
git ls-remote --exit-code --tags origin "refs/tags/v$VERSION" >/dev/null || found=$?
case $found in
  0) die "v$VERSION has been released already" ;;
  2) ;; # there is none
  *) die "cannot ask GitHub for its tags" ;;
esac
cat <<WHAT
Releases $VERSION, commit $commit:
  the images   $REPOSITORY:$VERSION and, the collector's own, $REPOSITORY:$VERSION-collector
  the chart    $CHART_REPOSITORY/cern-jobs-collector:$VERSION
  the tag      v$VERSION on GitHub
WHAT
confirmed
scripts/build.sh
scripts/push.sh
helm package "$chart" --destination build
scripts/chart-push.sh "build/cern-jobs-collector-$VERSION.tgz"
# There already when an earlier try could not push it. On another commit it is a mistake, and git says so.
[ "$(git rev-parse --quiet --verify "refs/tags/v$VERSION^{commit}")" = "$commit" ] || git tag --annotate --message "Release $VERSION" "v$VERSION"
git push origin "refs/tags/v$VERSION"
