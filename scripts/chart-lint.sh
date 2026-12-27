#!/usr/bin/env bash
# chart-testing's lint (helm lint, yamllint, the form of Chart.yaml) for each values file in ci/, and kubeconform: whether
# Kubernetes and the Prometheus operator would take what is rendered.
#
#   scripts/chart-lint.sh CHART
set -euo pipefail
. "$(dirname "$0")/lib.sh"
chart=${1:?usage: scripts/chart-lint.sh CHART}
bin=$(cd "$(dirname "$0")/.." && pwd)/build/bin
# The schemas at a fixed commit: what passes today does not fail tomorrow because somebody changed them, and a copy stays good.
# The copy is build/schemas, which the workflow keeps between runs, as GitHub's runners do not always reach that server.
mkdir -p "$bin/../schemas"
# Kubernetes' own are in one repository, the Prometheus operator's in another. One address for each kind, by its group, and
# not one place to look in after the other: kubeconform keeps no 404 (pkg/loader/http.go), so a first place that lacks a
# schema would be asked in every run, whatever has been kept.
kubernetes=yannh/kubernetes-json-schema/d1c4696e4196b30341bd6831f1eaead0585ce936
crds=datreeio/CRDs-catalog/949aa8790a8382b195262b7b0655f7c91989fb62
schema="https://raw.githubusercontent.com/{{if eq .Group \"monitoring.coreos.com\"}}$crds/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}"
schema+="{{else}}$kubernetes/{{.NormalizedKubernetesVersion}}-standalone{{.StrictSuffix}}/{{.ResourceKind}}{{.KindSuffix}}{{end}}.json"

# validate VERSION MANIFESTS: would a Kubernetes of that version take them? kubeconform tries each download three times, and
# all three have failed on GitHub's runners more than once a day (2026-12-27). So where it is a download that has failed, all
# that up to five times, as apache/pulsar-helm-chart does (hack/common.sh). What has been fetched stays.
validate() {
  local said try
  for try in 1 2 3 4 5; do
    if said=$(kubeconform -strict -summary -cache "$bin/../schemas" -kubernetes-version "$1" -schema-location "$schema" <<<"$2" 2>&1); then
      echo "$said"
      return
    fi
    echo "$said"
    if [ "$try" = 5 ] || [[ $said != *"downloading schema"* ]]; then return 1; fi
    echo "a schema could not be fetched: again in 5 s"
    sleep 5
  done
}

# The version is compared with the last release's by release.sh, and maintainers would be people: neither here.
ct lint --charts "$chart" --check-version-increment=false --validate-maintainers=false \
  --lint-conf "$bin/lintconf.yaml" --chart-yaml-schema "$bin/chart_schema.yaml" --helm-lint-extra-args --strict

for values in "$chart"/ci/*-values.yaml; do
  manifests=$(helm template ours "$chart" --namespace jobs --values "$values")
  for version in 1.36.0 1.37.0; do # today's cluster, and the one it goes to
    echo "kubeconform: ${values##*/}, Kubernetes $version"
    validate "$version" "$manifests"
  done
done
