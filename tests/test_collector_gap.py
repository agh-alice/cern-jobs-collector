"""The past of a subscription does not reach back for ever. What lies between it and the newest change that was there
before is lost, and only this tells."""

from __future__ import annotations

import time

import collector_rig
import rig
from collector_rig import Change


def past(begin_ms: int, job: int) -> list[str]:
    return [half for i in range(5) for half in Change(job + i, 7, begin_ms + i).halves()]


def gap(collector) -> float:
    return collector.metrics()["gap_seconds_total"]


def test_collector_tells_the_seconds_that_the_past_does_not_reach_back_over(image, empty, tmp_path):
    now = collector_rig.now_ms()
    empty_table = collector_rig.Collector(image, empty, tmp_path, "first", faster=10)
    empty_table.send(past(now - 60_000, 7_000_000))
    empty_table.wait_up(empty)
    rig.wait_for(lambda: len(collector_rig.rows(empty)) == 4, 15)  # the oldest millisecond is left out
    assert gap(empty_table) == 0, "there was nothing before"
    empty_table.kill()
    newest = now - 60_000 + 4

    overlapping = collector_rig.Collector(image, empty, tmp_path, "second", faster=10)
    overlapping.send(past(newest - 2, 7_000_100))
    rig.wait_for(lambda: len(collector_rig.rows(empty)) == 8, 15)
    assert gap(overlapping) == 0
    overlapping.kill()
    newest = newest - 2 + 4

    late = collector_rig.Collector(image, empty, tmp_path, "third", faster=10)
    late.send(past(newest + 30_000, 7_000_200))
    rig.wait_for(lambda: len(collector_rig.rows(empty)) == 12, 15)
    assert abs(gap(late) - 30) < 0.1
    assert "is lost: the past does not reach back over the break" in late.log.read_text()
    time.sleep(1)
    assert abs(gap(late) - 30) < 0.1, "once"
    late.kill()
