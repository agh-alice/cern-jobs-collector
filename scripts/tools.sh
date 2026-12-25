#!/usr/bin/env bash
# Puts one of the tools that `make` needs into build/bin, in a fixed version whose checksum is known. So a check finds the
# same here and on GitHub. The Makefile calls it when a tool is missing.
#
#   scripts/tools.sh TOOL
set -euo pipefail
. "$(dirname "$0")/lib.sh"
tool=${1:?usage: scripts/tools.sh TOOL}
github=https://github.com
more=() # files that belong to it and go into build/bin, too
case $tool in
  helm) version=4.3.3 file=linux-amd64/helm
    url=https://get.helm.sh/helm-v4.3.3-linux-amd64.tar.gz
    sum=6cdf79e68da335e67f615c89c9ff090ff4733dbfef5ee8fd5f93ffbdd7460656 ;;
  ct) version=3.15.0 file=ct more=(etc/lintconf.yaml etc/chart_schema.yaml)
    url=$github/helm/chart-testing/releases/download/v3.15.0/chart-testing_3.15.0_linux_amd64.tar.gz
    sum=467561730f25fe09d5e6cd09a3e1f6aa759871c657a57602947c716d9be2c583 ;;
  gitleaks) version=8.30.1 file=gitleaks
    url=$github/gitleaks/gitleaks/releases/download/v8.30.1/gitleaks_8.30.1_linux_x64.tar.gz
    sum=551f6fc83ea457d62a0d98237cbad105af8d557003051f41f3e7ca7b3f2470eb ;;
  helm-unittest) version=1.3.0 file=untt-linux-amd64
    url=$github/helm-unittest/helm-unittest/releases/download/v1.3.0/helm-unittest-linux-amd64-1.3.0.tgz
    sum=086174ce86e866266a70d1144764a8eac7dc04b9825141df09df0900773b040a ;;
  kubeconform) version=0.8.0 file=kubeconform
    url=$github/yannh/kubeconform/releases/download/v0.8.0/kubeconform-linux-amd64.tar.gz
    sum=9bc2bffbf71f261128533edaf912153948b7ff238f9a531ae6d34466ec287883 ;;
  promtool) version=3.17.0 file=prometheus-3.17.0.linux-amd64/promtool
    url=$github/prometheus/prometheus/releases/download/v3.17.0/prometheus-3.17.0.linux-amd64.tar.gz
    sum=9a73a05033c76ccec9dba2285eabdd897d347186908fa79417356f915fdb9427 ;;
  shellcheck) version=0.12.0 file=shellcheck-v0.12.0/shellcheck
    url=$github/koalaman/shellcheck/releases/download/v0.12.0/shellcheck-v0.12.0.linux.x86_64.tar.gz
    sum=11b3672390576d2dc9d7172d52d51a90f917100b07e0f840a1a96bcc6bc9294e ;;
  trivy) version=0.77.0 file=trivy # releases are immutable since the incident of March 2026, GHSA-69fq-xp46-6x23
    url=$github/aquasecurity/trivy/releases/download/v0.77.0/trivy_0.77.0_Linux-64bit.tar.gz
    sum=c9504e6ff8184b91e8e7266c84ad8538f76347f1e5488e07cb083855883cd9a6 ;;
  *) die "unknown tool: $tool" ;;
esac
bin=$(cd "$(dirname "$0")/.." && pwd)/build/bin
have=$bin/.$tool-$sum
if [ -x "$bin/$tool" ] && [ -e "$have" ]; then # another tool's line has changed, not this one's
  touch "$bin/$tool"
  exit
fi
if [ "$(uname -sm)" != "Linux x86_64" ]; then
  die "for $(uname -sm) there is no checksum here: install $tool $version yourself and link it as $bin/$tool"
fi
mkdir -p "$bin"
work=$(mktemp -d "$bin/../$tool.XXXXXX")
trap 'rm -rf "$work"' EXIT
echo "$tool $version from $url"
curl --fail --silent --show-error --location --retry 5 --retry-all-errors --output "$work/archive" "$url"
echo "$sum  $work/archive" | sha256sum --check --quiet
tar -xzf "$work/archive" -C "$work" "$file" "${more[@]}"
for one in "${more[@]}"; do install -m 644 "$work/$one" "$bin/"; done
install -m 755 "$work/$file" "$bin/$tool"
touch "$have"
