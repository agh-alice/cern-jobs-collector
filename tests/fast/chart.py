"""The chart, rendered."""

from __future__ import annotations

import subprocess
from pathlib import Path

import yaml

REPO = Path(__file__).resolve().parents[2]
CHART = REPO / "charts/cern-jobs-collector"
PRODUCTION = CHART / "ci/production-values.yaml"
MINIMAL = CHART / "ci/minimal-values.yaml"


def render(chart: Path, values: Path, *settings: str, namespace: str = "jobs") -> dict[tuple[str, str], dict]:
    """{(kind, name): object}"""
    command = ["helm", "template", "ours", str(chart), "--namespace", namespace, "--values", str(values)]
    for setting in settings:
        command += ["--set", setting]
    result = subprocess.run(command, capture_output=True, text=True)
    assert result.returncode == 0, result.stderr
    return {(d["kind"], d["metadata"]["name"]): d for d in yaml.safe_load_all(result.stdout) if d}
