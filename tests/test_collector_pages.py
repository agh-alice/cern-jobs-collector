"""What Prometheus and the kubelet see."""

from __future__ import annotations

import os
import re
import shutil
import socket
import subprocess
import time

import collector_rig
import rig
from collector_rig import Change

FAMILIES = {
    "changes_total", "changes_refused_total", "changes_waiting", "oldest_waiting_seconds", "changes_dropped_total", "rows_written_total", "rows_repeated_total",
    "writes_failed_total", "write_seconds", "change_to_row_seconds", "change_to_heard_seconds", "heard_to_row_seconds", "last_change_timestamp_seconds", "reconnects_total", "last_write_timestamp_seconds",
    "start_timestamp_seconds", "partitions_dropped_total", "heap_used_bytes", "heap_max_bytes", "gc_seconds_total", "gap_seconds_total", "library_errors_total", "changes_unresolved_total",
    "counts_rows_written_total", "counts_rows_repeated_total", "counts_writes_failed_total", "counts_refused_total", "counts_last_timestamp_seconds",
}  # fmt: skip


def families(text: str) -> set[str]:
    return set(re.findall(r"^# TYPE jobs_collector_(\S+) ", text, re.MULTILINE))


def check_metrics(text: str) -> None:
    """One block per family, its buckets in order, and what Prometheus's own check finds (promtool: CI has it)."""
    names = [re.sub(r"_(bucket|sum|count)$", "", line.split("{")[0].split(" ")[0]) for line in text.splitlines() if not line.startswith("#")]
    blocks = [n for i, n in enumerate(names) if i == 0 or names[i - 1] != n]
    assert len(blocks) == len(set(blocks)), blocks
    for histogram in ("write_seconds", "change_to_row_seconds", "change_to_heard_seconds", "heard_to_row_seconds"):
        limits = [float(x.replace("+Inf", "inf")) for x in re.findall(rf'jobs_collector_{histogram}_bucket{{le="([^"]+)"}}', text)]
        assert limits and limits == sorted(limits) and limits[-1] == float("inf"), limits
    promtool = shutil.which("promtool")
    if promtool is None:
        assert os.environ.get("REQUIRE_PROMTOOL") != "1", "promtool not on PATH"
        return
    result = subprocess.run([promtool, "check", "metrics"], input=text, capture_output=True, text=True)
    assert result.returncode == 0 and not result.stderr, result.stderr


def test_collector_metrics_are_all_there_from_the_start_and_prometheus_takes_them(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    before = collector.page("metrics")
    assert families(before) == FAMILIES
    check_metrics(before)
    metrics = collector.metrics()
    # all but the time spent cleaning memory: the Java machine may have done that before anybody asks
    moved = {name: value for name, value in metrics.items() if name.split("{")[0].endswith("_total") and name != "gc_seconds_total" and value}
    assert not moved, f"not 0 at the start: {moved}"
    assert {name for name in metrics if name.startswith("changes_refused_total")} == {
        f'changes_refused_total{{reason="{r}"}}' for r in ("malformed", "ambiguous", "other_cluster", "too_old", "by_database")
    }
    assert metrics['changes_total{status="DONE"}'] == 0
    assert {name for name in metrics if name.startswith("counts_refused_total")} == {
        f'counts_refused_total{{reason="{r}"}}' for r in ("malformed", "not_whole", "incomplete", "user", "full", "by_database")
    }
    assert metrics['counts_last_timestamp_seconds{of="sites"}'] == 0 == metrics['counts_last_timestamp_seconds{of="all_jobs"}']
    assert "alice_jobs_running" not in metrics
    collector.tell([Change(7_000_001, 15, collector_rig.now_ms())])
    rig.wait_for(lambda: collector.metrics()["rows_written_total"] == 1, 10)
    after = collector.page("metrics")
    check_metrics(after)
    metrics = collector.metrics()
    assert metrics['changes_total{status="DONE"}'] == 1 and metrics["write_seconds_count"] == 1 and metrics['change_to_row_seconds_bucket{le="5.0"}'] == 1
    assert abs(metrics["last_change_timestamp_seconds"] - time.time()) < 10 and abs(metrics["start_timestamp_seconds"] - time.time()) < 60
    assert metrics["heap_max_bytes"] > metrics["heap_used_bytes"] > 0
    assert collector.status("nothing") == 404
    collector.kill()


def test_collector_ready_once_stays_ready_and_healthy_without_a_database(image, server, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, faster=60, env={"SILENCE_SECONDS": "86400"})  # ten minutes are 10
    collector.wait_up(empty)
    server.stop()
    collector.tell([Change(7_000_001, 15, collector_rig.now_ms())])
    time.sleep(1)
    assert collector.status("readyz") in (200, 503)  # it has reached the table before the database went
    server._serve()
    empty._conn = None
    rig.wait_for(lambda: collector.status("readyz") == 200, 20, 0.05)
    server.stop()
    time.sleep(12)  # longer than any thread may be silent
    assert collector.status("readyz") == 200, "not ready would only let Kubernetes take it away, with all that waits"
    assert collector.status("healthz") == 200, "a new start would not bring the database back"
    server._serve()
    empty._conn = None
    collector.kill()


def test_collector_started_without_a_database_is_not_ready_until_it_has_one(image, server, empty, tmp_path):
    server.stop()
    collector = collector_rig.Collector(image, empty, tmp_path)
    rig.wait_for(lambda: collector.status("healthz") == 200, 30, 0.05)
    collector.tell([Change(7_000_001, 15, collector_rig.now_ms())])
    rig.wait_for(lambda: collector.total("changes_total") == 1, 10)
    assert collector.status("readyz") == 503
    server._serve()
    rig.wait_for(lambda: collector.status("readyz") == 200, 20, 0.1)
    collector.kill()


def test_collector_that_has_heard_nothing_is_not_ready(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    time.sleep(1)
    assert collector.status("readyz") == 503 and collector.status("healthz") == 200
    collector.kill()


def test_collector_that_subscribes_to_nothing_says_so_and_is_never_ready(image, empty, tmp_path):
    # the program itself, as when the image is tried out; MonalisaSource is not made, or it would leave its settings behind
    collector = collector_rig.Collector(image, empty, tmp_path, env={"MONALISA_LOOKUP": "none"}, main="JobsCollector")
    collector.wait_up(empty)  # the database is reached
    time.sleep(1)
    assert collector.status("readyz") == 503
    assert "subscribed to nothing, so it never becomes ready" in collector.log.read_text()
    assert not (collector.state / "App.properties").exists()
    collector.kill()


def test_collector_lives_when_a_thread_of_the_library_dies(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    collector.send(["die"])
    rig.wait_for(lambda: collector.metrics()["library_errors_total"] == 1, 10)
    change = Change(7_000_001, 15, collector_rig.now_ms())
    collector.tell([change])
    collector_rig.wait_rows(empty, [change], 10)
    assert collector.process.poll() is None
    collector.kill()


def test_collector_sum_of_the_lateness_never_falls(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    collector.tell([Change(7_000_001, 15, collector_rig.now_ms() + 1_800_000)])  # as with a clock of ours that is behind
    rig.wait_for(lambda: collector.metrics()["rows_written_total"] == 1, 10)
    assert collector.metrics()["change_to_row_seconds_sum"] == 0
    collector.kill()


def test_collector_a_reader_that_sends_half_a_request_does_not_hold_up_the_probes(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    with socket.create_connection(("127.0.0.1", collector.metrics_port)) as stuck:
        stuck.sendall(b"GET /metr")
        time.sleep(0.5)
        assert collector.status("healthz") == 200
    collector.kill()


def test_collector_lets_what_others_print_go_nowhere_and_keeps_its_own_lines(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    collector.send(["print", "die"])
    rig.wait_for(lambda: collector.metrics()["library_errors_total"] == 1, 10)
    log = collector.log.read_text()
    assert "a thread of the library has died" in log and "as the library prints" not in log
    collector.kill()


def test_collector_splits_the_time_from_a_change_to_its_row_where_it_was_heard(image, empty, tmp_path):
    """Until heard: CERN's way and what is between; until the row is committed: ours. The same rows, so that the two add up."""
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    held = empty.connect()
    held.autocommit = False
    held.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    now = collector_rig.now_ms()
    changes = [Change(7_000_001 + i, 15, now - 7000) for i in range(3)]  # of one millisecond, as a split master job's parts
    collector.tell(changes)
    rig.wait_for(lambda: collector.total("changes_total") == 3, 10)
    time.sleep(2)
    held.rollback()
    held.close()
    rig.wait_for(lambda: collector.metrics()["rows_written_total"] == 3, 10)
    collector.tell(changes)  # again: their rows are there, so nothing is measured
    rig.wait_for(lambda: collector.metrics()["rows_repeated_total"] == 3, 10)
    metrics = collector.metrics()
    for name in ("change_to_heard_seconds", "heard_to_row_seconds", "change_to_row_seconds"):
        assert metrics[f"{name}_count"] == 3, name
    assert 3 * 7 <= metrics["change_to_heard_seconds_sum"] < 3 * 9, "7 s from the change to where it was heard"
    assert 3 * 1.5 < metrics["heard_to_row_seconds_sum"] < 3 * 8, "2 s that the table was held"
    parts = metrics["change_to_heard_seconds_sum"] + metrics["heard_to_row_seconds_sum"]
    assert abs(parts - metrics["change_to_row_seconds_sum"]) < 0.01
    collector.kill()
