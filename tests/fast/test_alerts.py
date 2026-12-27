"""promtool's unit tests of the alerts, tests/alerts, against the rules as the chart renders them."""

from __future__ import annotations

import shutil
import subprocess

import pytest
import yaml
from chart import CHART, PRODUCTION, REPO, render

TESTS = sorted((REPO / "tests/alerts").glob("*.test.yaml"))


@pytest.fixture(scope="module")
def groups():
    rendered = render(CHART, PRODUCTION, "collector.enabled=true", "collector.settings.JOB_INFO=on")
    return [group for (kind, _), rule in rendered.items() if kind == "PrometheusRule" for group in rule["spec"]["groups"]]


def promtool(directory, *arguments):
    result = subprocess.run(["promtool", *arguments], cwd=directory, capture_output=True, text=True)
    assert result.returncode == 0, result.stdout + result.stderr


def test_prometheus_takes_the_rules(groups, tmp_path):
    """With their annotations: these are templates, too."""
    (tmp_path / "rules.yaml").write_text(yaml.safe_dump({"groups": groups}))
    promtool(tmp_path, "check", "rules", "rules.yaml")


@pytest.mark.parametrize("test", TESTS, ids=lambda path: path.name.removesuffix(".test.yaml"))
def test_alerts(groups, tmp_path, test):
    """Without annotations: they are prose, and promtool would want every test to repeat them."""
    bare = [{**group, "rules": [{k: v for k, v in rule.items() if k != "annotations"} for rule in group["rules"]]} for group in groups]
    (tmp_path / "rules.yaml").write_text(yaml.safe_dump({"groups": bare}))
    shutil.copy(test, tmp_path)
    promtool(tmp_path, "test", "rules", test.name)


def test_every_alert_has_a_test(groups):
    tested = "".join(test.read_text() for test in TESTS)
    assert {rule["alert"] for group in groups for rule in group["rules"] if rule["alert"] not in tested} == set()
