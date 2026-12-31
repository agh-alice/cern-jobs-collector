"""What the chart's own unit tests (charts/cern-jobs-collector/tests) cannot see: the shell scripts in it, run for real with
stand-ins, what it has to have in common with the programs, and the chart as a dependency of another one."""

from __future__ import annotations

import os
import re
import shutil
import signal
import subprocess
import time
from pathlib import Path

import pytest
import yaml
from chart import CHART, MINIMAL, PRODUCTION, REPO, render

NOW = render(CHART, PRODUCTION)
OWN_LOOPS = render(CHART, PRODUCTION, "mlclient.detailLoops=true", "fetcher.enabled=false")


def pod(docs, name):
    return docs["Deployment", name]["spec"]["template"]["spec"]


def container(docs, name, which):
    return next(c for c in pod(docs, name)["containers"] if c["name"] == which)


def watch_script(docs) -> str:
    return docs["ConfigMap", "mlclient-watch"]["data"]["watch.sh"]


def rounds(directory: Path, script: str, answers: str, n: int) -> str:
    """The watch script with a psql, a touch and a sleep of our own: for each time it asked whether it then renewed the
    sign of life (+) or not (-)."""
    log = directory / "log"
    log.write_text("")
    fakes = {
        "psql": f'n=$(grep -c ask {log}); echo ask >> {log}; [ "$n" -lt {n} ] || exec /bin/sleep 60\n{answers}',
        "touch": f"echo touch >> {log}",
        "sleep": "",
    }
    for name, body in fakes.items():
        (directory / name).write_text(f"#!/bin/sh\n{body}\n")
        (directory / name).chmod(0o755)
    process = subprocess.Popen(["bash", "-c", script], env={"PATH": f"{directory}:{os.environ['PATH']}"}, start_new_session=True)
    deadline = time.monotonic() + 100
    while log.read_text().count("ask") <= n and time.monotonic() < deadline:
        time.sleep(0.05)
    os.killpg(process.pid, signal.SIGKILL)
    process.wait()
    return "".join("+" if "touch" in one else "-" for one in log.read_text().split("ask\n")[1 : n + 1])


def test_watch_goes_by_the_newest_reports(tmp_path):
    script = watch_script(NOW)
    assert "n_tup" not in script, "the fetcher writes to job_info, too"
    assert rounds(tmp_path, script, "echo t", 5) == "+++++"
    assert rounds(tmp_path, script, "echo f", 5) == "-----"


def test_watch_neither_trusts_nor_blames_a_database_that_does_not_answer(tmp_path):
    silent = rounds(tmp_path, watch_script(NOW), "exit 2", 160)  # what a timeout and a missing database look like
    assert re.fullmatch(r"\+{60}-{14}\+{61}-{14}\+*", silent), f"ten minutes of patience, then long enough for a restart, and again: {silent}"


def test_watch_of_mlclient_with_its_own_loops_goes_by_the_rows(tmp_path):
    script = watch_script(OWN_LOOPS)
    assert rounds(tmp_path, script, f"grep -c ask {tmp_path}/log", 5) == "+++++", "rows arrive"
    assert rounds(tmp_path, script, "echo 77", 5) == "+----", "the counter stands still"
    assert rounds(tmp_path, script, "exit 2", 5) == "+++++", "no answer from the database"


def test_the_probe_reads_what_the_watch_writes(tmp_path):
    client = container(NOW, "mlclient", "client")
    mounts = [{m["name"] for m in container(NOW, "mlclient", c)["volumeMounts"]} for c in ("client", "watch")]
    assert mounts[0] & mounts[1] == {"watch-state"}
    probe = client["livenessProbe"]["exec"]["command"][2].replace("/watch/", f"{tmp_path}/")
    state = tmp_path / "rows-arriving"
    state.touch()
    alive = [subprocess.run(["sh", "-c", probe]).returncode == 0]
    os.utime(state, (time.time() - 61,) * 2)
    alive.append(subprocess.run(["sh", "-c", probe]).returncode == 0)
    assert alive == [True, False]


def test_every_start_of_the_fetcher_finds_an_empty_directory_but_for_the_stop(tmp_path):
    (line,) = re.findall(r"^\s*(find .*)$", container(NOW, "job-details-fetcher", "fetcher")["command"][2], re.MULTILINE)
    for path in ("traces/350000/3500000001.log", "userkey.pem", "tmp1234", "stop"):
        (tmp_path / path).parent.mkdir(parents=True, exist_ok=True)
        (tmp_path / path).touch()
    subprocess.run(["sh", "-c", line], env={**os.environ, "STATE_DIR": str(tmp_path)}, check=True)
    assert os.listdir(tmp_path) == ["stop"]


def test_a_start_after_a_crash_keeps_what_is_left_of_the_allowance(tmp_path):
    """Else every crash would begin with a full one (src/Allowance.java)."""
    (line,) = re.findall(r"^\s*(find .*)$", container(NOW, "job-details-fetcher", "fetcher")["command"][2], re.MULTILINE)
    for path in ("allowance", "allowance.new", "tmp1234", "stop"):
        (tmp_path / path).touch()
    subprocess.run(["sh", "-c", line], env={**os.environ, "STATE_DIR": str(tmp_path)}, check=True)
    assert sorted(os.listdir(tmp_path)) == ["allowance", "stop"]
    name = re.search(r'resolveSibling\("(\w+)"\)', (REPO / "src/Brake.java").read_text())[1]
    assert name == "allowance", "the file that the program writes"


def test_the_fetcher_gets_every_setting_it_needs():
    needed = set(re.findall(r'(?:need|number|unlessFalse)\("(\w+)"\)', (REPO / "src/Fetcher.java").read_text()))

    def given(rendered) -> set:
        return {e["name"] for e in container(rendered, "job-details-fetcher", "fetcher")["env"]}

    without_mlclient = render(CHART, PRODUCTION, "mlclient.enabled=false", "collector.enabled=true", "collector.settings.JOB_INFO=on")
    # the wait for a job that runs is given only where MLClient is off
    assert needed and needed - {"RUNNING_ASK_SECONDS"} <= given(NOW) and needed <= given(without_mlclient)
    assert "RUNNING_ASK_SECONDS" not in given(NOW)


def test_the_alerts_ask_for_metrics_that_the_fetcher_has():
    metrics = (REPO / "src/Metrics.java").read_text()
    for group in NOW["PrometheusRule", "job-details-fetcher"]["spec"]["groups"]:
        for rule in group["rules"]:
            for metric in re.findall(r"job_details_(\w+)", rule["expr"]):
                assert re.search(f'(family|one)\\(s, "{metric}"', metrics), metric


def test_the_new_collector_reads_every_setting_the_chart_gives_it_and_no_other():
    # a setting under a wrong name would be left to its default without a word
    read = set(re.findall(r'(?:need|number|onOrOff|getOrDefault)\("([A-Z_]+)"', (REPO / "src/JobsCollector.java").read_text()))
    given = {e["name"] for e in container(render(CHART, PRODUCTION, "collector.enabled=true"), "jobs-collector", "collector")["env"]}
    # read by glibc, under Java (docs/chart.md)
    assert given == read | {"MALLOC_ARENA_MAX"}


def test_the_new_collector_has_the_metrics_that_alerts_and_status_ask_for():
    source = REPO / "src/CollectorMetrics.java"
    asked = (REPO / "scripts/status.sh").read_text()
    docs = render(CHART, PRODUCTION, "collector.enabled=true")
    asked += "".join(rule["expr"] for group in docs["PrometheusRule", "jobs-collector"]["spec"]["groups"] for rule in group["rules"])
    names = set(re.findall(r"jobs_collector_(\w+)", asked))
    assert len(names) >= 6
    own, of_java = source.read_text(), (REPO / "src/Jvm.java").read_text()
    assert {name for name in names if not re.search(f'(family|one)\\(s, "{name}"', own) and f'prefix + "{name}"' not in of_java} == set()


def in_bytes(quantity: str) -> int:
    number, unit = re.fullmatch(r"(\d+)(Mi|Gi)", quantity).groups()
    return int(number) * {"Mi": 2**20, "Gi": 2**30}[unit]


def test_the_memory_holds_the_java_heap():
    collector = container(NOW, "mlclient", "client")
    heap = in_bytes(re.search(r"-Xmx(\d+)G ", collector["command"][2])[1] + "Gi")
    assert in_bytes(collector["resources"]["limits"]["memory"]) > 1.25 * heap, "Java needs room beside its heap"
    assert in_bytes(collector["resources"]["requests"]["memory"]) >= heap
    fetcher = container(NOW, "job-details-fetcher", "fetcher")
    heap = in_bytes(re.search(r"-Xmx(\d+)g ", fetcher["command"][2])[1] + "Gi")
    (state,) = (v["emptyDir"]["sizeLimit"] for v in pod(NOW, "job-details-fetcher")["volumes"] if v["name"] == "state")
    assert in_bytes(fetcher["resources"]["limits"]["memory"]) > heap + in_bytes(state), "the traces in memory count, too"


def test_no_secret_is_rendered_and_every_password_is_a_reference():
    for docs in (NOW, OWN_LOOPS, render(CHART, MINIMAL)):
        assert "Secret" not in {kind for kind, _ in docs}
        for (kind, name), doc in docs.items():
            if kind == "Deployment":
                spec = pod(docs, name)
                for one in spec["containers"] + spec.get("initContainers", []):
                    for variable in one.get("env", []):
                        if re.search("PASS|SECRET|TOKEN", variable["name"]):
                            assert "secretKeyRef" in variable["valueFrom"], f"{name}: {variable['name']}"


def changed_chart(tmp_path, file: str, old: str, new: str) -> dict:
    """The chart as rendered for production, after `old` in one of its files has become `new`."""
    copy = tmp_path / "chart"
    shutil.copytree(CHART, copy)
    text = (copy / file).read_text()
    assert text.count(old) == 1, f"{old!r} in {file}"
    (copy / file).write_text(text.replace(old, new))
    return render(copy, PRODUCTION)


def templates(docs) -> dict:
    """The pod template of each Deployment: when it changes, the pods are replaced."""
    return {name: d["spec"]["template"] for (kind, name), d in docs.items() if kind == "Deployment"}


@pytest.mark.parametrize(
    "file, old, new, part",
    [
        ("files/job-tables.sql", "CREATE TABLE IF NOT EXISTS mon_jdls", "CREATE TABLE  IF NOT EXISTS mon_jdls", "job-details-fetcher"),
        ("files/job-details-indexes.sql", "GRANT SELECT", "GRANT  SELECT", "job-details-fetcher"),
        ("templates/mlclient.yaml", "sleep 10 & wait", "sleep 11 & wait", "mlclient"),
        ("templates/mlclient.yaml", "sslmode={{ .Values.mlclient.sslMode }}", "connectTimeout=5\nsslmode={{ .Values.mlclient.sslMode }}", "mlclient"),
        ("templates/certificate-watch.yaml", "level: info", "level: debug", "cert-exporter"),
    ],
)
def test_a_configmap_that_is_read_at_the_start_replaces_the_pod_when_it_changes(tmp_path, file, old, new, part):
    docs = changed_chart(tmp_path, file, old, new)
    name = next(name for name in templates(docs) if name.endswith(part))
    assert {key: d for key, d in docs.items() if key[0] == "ConfigMap"} != {key: d for key, d in NOW.items() if key[0] == "ConfigMap"}, "the change is in a ConfigMap"
    assert templates(docs)[name]["metadata"]["annotations"] != templates(NOW)[name]["metadata"]["annotations"]
    assert {n: t for n, t in templates(docs).items() if n != name} == {n: t for n, t in templates(NOW).items() if n != name}, "and no other pod"


def test_every_deployment_with_a_configmap_has_its_checksum():
    for name, template in templates(NOW).items():
        mounted = [v for v in template["spec"].get("volumes", []) if "configMap" in v]
        assert bool(mounted) == ("checksum/config" in template["metadata"].get("annotations", {})), name


def test_a_new_version_of_the_chart_alone_replaces_no_pod(tmp_path):
    version = yaml.safe_load((CHART / "Chart.yaml").read_text())["version"]
    docs = changed_chart(tmp_path, "Chart.yaml", f"\nversion: {version}\n", "\nversion: 99.0.0\n")
    assert templates(docs) == templates(NOW)


@pytest.mark.parametrize("values", sorted((CHART / "ci").glob("*-values.yaml")), ids=lambda path: path.stem)
def test_as_a_dependency_of_another_chart_it_renders_the_same(tmp_path, values):
    version = yaml.safe_load((CHART / "Chart.yaml").read_text())["version"]
    dependency = {"name": CHART.name, "version": version, "repository": f"file://{CHART}"}
    (tmp_path / "Chart.yaml").write_text(yaml.safe_dump({"apiVersion": "v2", "name": "parent", "version": "1.0.0", "dependencies": [dependency]}))
    (tmp_path / "parent-values.yaml").write_text(yaml.safe_dump({"global": {"anything": 1}, CHART.name: yaml.safe_load(values.read_text())}))
    ours_alone = {**os.environ, **{f"HELM_{kind}_HOME": str(tmp_path / "helm") for kind in ("CONFIG", "CACHE", "DATA")}}  # not the repositories of whoever runs this
    subprocess.run(["helm", "dependency", "update", "--skip-refresh", str(tmp_path)], check=True, capture_output=True, env=ours_alone)
    assert render(tmp_path, tmp_path / "parent-values.yaml") == render(CHART, values)
