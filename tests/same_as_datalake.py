#!/usr/bin/env python3
"""Whether this chart renders what datalake-v2 renders today for the same parts: the objects that run in production.

    tests/same_as_datalake.py CHECKOUT      a checkout of agh-alice/datalake-v2; `make chart-compare` fetches it

Three states: production, the collector with its own loops, and the fetcher that only looks. datalake-v2 is rendered as it
is. Its addresses are read from its values and handed to our chart, so none of them is written down here.

Every difference has to be one of DIFFERENCES, and each of these has to occur. No difference is allowed in a pod or in a
selector: moving to this chart restarts nothing. Once production runs from this chart, this file has done its work."""

from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path

import yaml

CHART = Path(__file__).resolve().parents[1] / "charts/cern-jobs-collector"
NAMESPACE = "datalake-orchestration"
OURS = ("mlclient", "job-details-fetcher")  # what the names of our objects begin with
STAYS = ("ExternalSecret",)  # datalake-v2 goes on filling the Secrets

ORIGINAL = {"mlclient.image.repository": "groundnuty/mlclient", "mlclient.image.digest": "sha256:6a254de3263160ada63b9ecf9ab9e601a38950081acd22579241e4b7390ca06d"}
MADE_UP = {"image.digest": "sha256:" + "0" * 64}  # what datalake-v2's overlays have
STATES = {
    "production": ([], {}),
    "the collector with its own loops": (["values-mlclient.yaml"], {**ORIGINAL, "mlclient.detailLoops": "true", "fetcher.enabled": "false"}),
    "a fetcher that only looks": (
        ["values-fetcher-looks.yaml"],
        {**ORIGINAL, **MADE_UP, "mlclient.detailLoops": "true", "fetcher.maxRequestsPerSecond": "0", "fetcher.maxConnections": "0"},
    ),
}

ANNOTATIONS = r"/spec/groups/\d+/rules/\d+/annotations/"


def sql(text: str) -> list[str]:
    return [line for line in text.splitlines() if line.strip() and not line.startswith("--")]


#: what differs on purpose: a name, and whether (kind, path, theirs, ours) is a case of it
DIFFERENCES = {
    "the recommended labels, on the objects, not on their pods": lambda kind, path, theirs, ours: (
        re.fullmatch(r"/metadata/labels/(helm\.sh/chart|app\.kubernetes\.io/[a-z-]+)", path) and theirs is None
    ),
    "the alerts' texts: they name the Secret and the runbook of this repository": lambda kind, path, theirs, ours: (
        kind == "PrometheusRule" and re.fullmatch(ANNOTATIONS + "(summary|description)", path) and theirs and ours
    ),
    "the alerts' link is called runbook_url, as is usual, and is a link": lambda kind, path, theirs, ours: (
        kind == "PrometheusRule" and re.fullmatch(ANNOTATIONS + "runbook(_url)?", path) and (theirs is None or ours is None)
    ),
    "two alerts of how complete the work is, after theirs: their fetcher does not measure it": lambda kind, path, theirs, ours: (
        kind == "PrometheusRule" and re.fullmatch(r"/spec/groups/0/rules/[67]/.+", path) and theirs is None
    ),
    "comments in the index script": lambda kind, path, theirs, ours: kind == "ConfigMap" and path == "/data/indexes.sql" and sql(theirs) == sql(ours),
}


def render(chart: Path, files: list[Path], settings: dict[str, str]) -> dict[tuple[str, str], dict]:
    command = ["helm", "template", "x", str(chart), "--namespace", NAMESPACE]
    command += [a for f in files for a in ("--values", str(f))] + [a for k, v in settings.items() for a in ("--set", f"{k}={v}")]
    out = subprocess.run(command, capture_output=True, text=True)
    if out.returncode:
        sys.exit(f"{' '.join(command)}\n{out.stderr}")
    return {(d["kind"], d["metadata"]["name"]): d for d in yaml.safe_load_all(out.stdout) if d}


def flat(value, path: str = "") -> dict[str, object]:
    """{path: value} of everything in it. Empty lists and maps count, too, and so does the order of a list."""
    items = value.items() if isinstance(value, dict) else enumerate(value) if isinstance(value, list) else ()
    found = {k: v for key, inner in items for k, v in flat(inner, f"{path}/{key}").items()}
    return found or {path: value}


def theirs_and_ours(checkout: Path, overlays: list[str], settings: dict[str, str]):
    chart = checkout / "envs/prod/orchestration"
    values = yaml.safe_load((chart / "values.yaml").read_text())
    addresses = {"database.host": f"{values['landingDbCluster']}-rw.datalake-storage.svc", "mlclient.apmonConfig": values["mlclient"]["apmonConfig"]}
    today = render(chart, [chart / f for f in overlays], {})
    today = {key: d for key, d in today.items() if key[0] not in STAYS and key[1].startswith(OURS)}
    return today, render(CHART, [CHART / "ci/production-values.yaml"], {**addresses, **settings})


def compare(checkout: Path) -> int:
    seen, wrong = dict.fromkeys(DIFFERENCES, 0), 0
    for state, (overlays, settings) in STATES.items():
        today, new = theirs_and_ours(checkout, overlays, settings)
        print(f"{state}: {len(today)} objects today, {len(new)} from this chart")
        for key in sorted(today.keys() ^ new.keys()):
            wrong += 1
            print(f"  only {'today' if key in today else 'from this chart'}: {'/'.join(key)}")
        for key in sorted(today.keys() & new.keys()):
            a, b = flat(today[key]), flat(new[key])
            for path in sorted(a.keys() | b.keys()):
                if path in a and path in b and a[path] == b[path] and type(a[path]) is type(b[path]):
                    continue
                name = next((n for n, is_one in DIFFERENCES.items() if is_one(key[0], path, a.get(path), b.get(path))), None)
                if name:
                    seen[name] += 1
                else:
                    wrong += 1
                    print(f"  {'/'.join(key)} {path}\n    today: {a.get(path)!r}\n    here:  {b.get(path)!r}")
    print("on purpose:")
    for name, times in seen.items():
        print(f"  {times:4} {name}")
        wrong += not times  # nothing on the list that is not true any more
    print("equal but for that" if not wrong else f"NOT EQUAL: {wrong} differences that are not on the list, or on the list and not there")
    return int(wrong > 0)


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    sys.exit(compare(Path(sys.argv[1])))
