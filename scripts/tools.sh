#!/usr/bin/env bash
# Puts one of the tools that `make` needs into build/bin, in a fixed version whose checksum is known. So a check finds the
# same here and on GitHub. The Makefile calls it when a tool is missing.
#
#   scripts/tools.sh TOOL
set -euo pipefail
. "$(dirname "$0")/lib.sh"
tool=${1:?usage: scripts/tools.sh TOOL}
github=https://github.com
case $tool in
  promtool) version=3.17.0 file=prometheus-3.17.0.linux-amd64/promtool
    url=$github/prometheus/prometheus/releases/download/v3.17.0/prometheus-3.17.0.linux-amd64.tar.gz
    sum=9a73a05033c76ccec9dba2285eabdd897d347186908fa79417356f915fdb9427 ;;
  shellcheck) version=0.12.0 file=shellcheck-v0.12.0/shellcheck
    url=$github/koalaman/shellcheck/releases/download/v0.12.0/shellcheck-v0.12.0.linux.x86_64.tar.gz
    sum=11b3672390576d2dc9d7172d52d51a90f917100b07e0f840a1a96bcc6bc9294e ;;
  *) die "unknown tool: $tool" ;;
esac
bin=$(cd "$(dirname "$0")/.." && pwd)/build/bin
if [ "$(uname -sm)" != "Linux x86_64" ]; then
  die "for $(uname -sm) there is no checksum here: install $tool $version yourself and link it as $bin/$tool"
fi
mkdir -p "$bin"
work=$(mktemp -d "$bin/../$tool.XXXXXX")
trap 'rm -rf "$work"' EXIT
echo "$tool $version from $url"
curl --fail --silent --show-error --location --retry 3 --output "$work/archive" "$url"
echo "$sum  $work/archive" | sha256sum --check --quiet
tar -xzf "$work/archive" -C "$work" "$file"
install -m 755 "$work/$file" "$bin/$tool"
