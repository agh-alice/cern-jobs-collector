"""At the rate it is sized for, and with more waiting than it may keep."""

from __future__ import annotations

import time

import collector_rig
import pytest
import receiver
import rig
from collector_rig import Change
from test_paths import on


@pytest.mark.parametrize("paths", ["off", "on", "stalled"])
def test_collector_takes_10000_at_once_and_then_2500_a_second(image, empty, tmp_path, paths):
    """With paths, too: taken by a receiver, and by one that sends the head of an answer and then nothing."""
    to = None if paths == "off" else receiver.Receiver("stall" if paths == "stalled" else "take")
    env = {} if to is None else on(to, OTEL_BSP_SCHEDULE_DELAY="5000" if paths == "on" else "200")
    collector = collector_rig.Collector(image, empty, tmp_path, env=env)
    collector.wait_up(empty)
    total = 0
    now = collector_rig.now_ms()
    collector.tell(Change(7_000_000 + i, 7, now, f"wn{i % 3000}.example") for i in range(10_000))
    total += 10_000
    rig.wait_for(lambda: collector.metrics()["rows_written_total"] == total, 20, 0.05)
    at_once = (collector_rig.now_ms() - now) / 1000
    began = time.monotonic()
    cpu = rig.Fetcher.cpu_seconds(collector)  # of any program, by its /proc
    for tick in range(200):  # 250 every 100 ms, for 20 s
        now = collector_rig.now_ms()
        collector.tell(Change(8_000_000 + 250 * tick + i, 10, now, f"wn{(tick + i) % 3000}.example") for i in range(250))
        total += 250
        time.sleep(max(0, began + (tick + 1) / 10 - time.monotonic()))
    took = time.monotonic() - began
    rig.wait_for(lambda: collector.metrics()["rows_written_total"] == total, 20, 0.05)
    cpu = rig.Fetcher.cpu_seconds(collector) - cpu
    memory = rig.Fetcher.most_memory_mb(collector)
    metrics = collector.metrics()
    median, p99, most = empty.rows(
        "SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY late), percentile_cont(0.99) WITHIN GROUP (ORDER BY late), max(late) "
        "FROM (SELECT extract(epoch FROM written_at - status_time) AS late FROM job_status_changes WHERE job_id >= 8000000) x"
    )[0]
    print(
        f"\n10,000 at once were all written after {at_once:.2f} s. Then 50,000 in {took:.1f} s: from the change to its row median {median:.2f} s, "
        f"99 % {p99:.2f} s, most {most:.2f} s; {metrics['write_seconds_count']:.0f} batches, {1000 * metrics['write_seconds_sum'] / metrics['write_seconds_count']:.0f} ms each; "
        f"heap used {metrics['heap_used_bytes'] / 2**20:.0f} MB, {metrics['gc_seconds_total']:.2f} s collecting garbage, "
        f"{cpu:.2f} s of processor for the 50,000, most memory {memory} MB (paths {paths})"
    )
    assert took < 25
    if paths == "stalled":
        assert to.stalled and not to.bodies
        to.stop()
    elif to:
        sent = metrics['path_spans_exported_total{result="sent"}']
        print(f"paths: {sent:.0f} spans sent in {len(to.bodies)} exports, {to.bytes() / max(1, sent):.0f} bytes a span as sent")
        assert sent > 0 and metrics['path_spans_exported_total{result="failed"}'] == 0
        to.stop()
    assert metrics["changes_dropped_total"] == 0 and metrics["writes_failed_total"] == 0
    assert metrics['change_to_row_seconds_bucket{le="5.0"}'] >= 0.99 * total
    assert p99 < 5
    collector.kill()


def test_collector_over_its_memory_limit_drops_the_newest_and_goes_on(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, env={"MAX_CHANGES_IN_MEMORY": "1000"})
    collector.wait_up(empty)
    lock = empty.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    changes = collector_rig.lives(500)
    collector.tell(changes[:3000])
    rig.wait_for(lambda: collector.metrics()["changes_dropped_total"] == 2000, 10)
    assert collector.metrics()["changes_waiting"] == 1000
    assert collector.status("healthz") == 200
    lock.rollback()
    lock.close()
    collector_rig.wait_rows(empty, changes[:1000], 30)
    collector.tell(changes[3000:])
    collector_rig.wait_rows(empty, changes[:1000] + changes[3000:], 10)
    assert collector.metrics()["changes_dropped_total"] == 2000
    collector.kill()
