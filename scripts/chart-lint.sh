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
mkdir -p "$bin/../schemas"
kubernetes=https://raw.githubusercontent.com/yannh/kubernetes-json-schema/d1c4696e4196b30341bd6831f1eaead0585ce936
crds=https://raw.githubusercontent.com/datreeio/CRDs-catalog/949aa8790a8382b195262b7b0655f7c91989fb62

# The version is compared with the last release's by release.sh, and maintainers would be people: neither here.
ct lint --charts "$chart" --check-version-increment=false --validate-maintainers=false \
  --lint-conf "$bin/lintconf.yaml" --chart-yaml-schema "$bin/chart_schema.yaml" --helm-lint-extra-args --strict

for values in "$chart"/ci/*-values.yaml; do
  for version in 1.36.0 1.37.0; do # today's cluster, and the one it goes to
    echo "kubeconform: ${values##*/}, Kubernetes $version"
    helm template ours "$chart" --namespace jobs --values "$values" | kubeconform -strict -summary -cache "$bin/../schemas" -kubernetes-version "$version" \
      -schema-location "$kubernetes/{{.NormalizedKubernetesVersion}}-standalone{{.StrictSuffix}}/{{.ResourceKind}}{{.KindSuffix}}.json" \
      -schema-location "$crds/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json"
  done
done
