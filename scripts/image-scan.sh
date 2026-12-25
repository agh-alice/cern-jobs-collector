#!/usr/bin/env bash
# The size of images, and how many known vulnerabilities Trivy finds in them, by severity: what another base is worth.
# No gate: nothing fails for what it finds. https://trivy.dev/latest/docs/target/container_image/
#
#   scripts/image-scan.sh IMAGE...
set -euo pipefail
. "$(dirname "$0")/lib.sh"
: "${1:?usage: scripts/image-scan.sh IMAGE...}"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
for image in "$@"; do
  compressed=$(docker save "$image" | gzip -1 | wc -c) # about what a node has to pull
  trivy image --quiet --scanners vuln --format json --output "$work/report.json" "$image"
  python3 -I -c '
import collections, json, sys

image, compressed, report = sys.argv[1], int(sys.argv[2]), json.load(open(sys.argv[3]))
found, fixable = collections.Counter(), collections.Counter()
for result in report.get("Results", []):
    for one in result.get("Vulnerabilities", []):
        found[one["Severity"]] += 1
        fixable[one["Severity"]] += bool(one.get("FixedVersion"))
print(f"{image}: about {compressed / 1e6:.0f} MB compressed; known vulnerabilities: " + ", ".join(
    f"{severity} {found[severity]} ({fixable[severity]} with a fixed version)" for severity in ("CRITICAL", "HIGH", "MEDIUM", "LOW", "UNKNOWN")))
worst = [one for result in report.get("Results", []) for one in result.get("Vulnerabilities", []) if one["Severity"] == "CRITICAL"]
if len(worst) <= 10:  # few enough to name
    for one in worst:
        print("  critical:", one["VulnerabilityID"], one.get("PkgPath") or one["PkgName"], one.get("InstalledVersion"), "fixed in", one.get("FixedVersion") or "none")
' "$image" "$compressed" "$work/report.json"
done
