"""Silence is the only sign of a lost subscription: another proxy first, and the end only when that does not help."""

from __future__ import annotations

import time

import collector_rig
import rig
from collector_rig import Change

ASKS = "the test source is asked for another proxy"


def asked(collector) -> int:
    return collector.log.read_text().count(ASKS) if collector.log.exists() else 0


def test_collector_asks_for_another_proxy_and_goes_on_when_that_helps(image, empty, tmp_path):
    # ten times faster: 30 s of silence are 3, the 60 s of patience are 6
    collector = collector_rig.Collector(image, empty, tmp_path, faster=10)
    collector.wait_up(empty)
    changes = collector_rig.lives(20)
    collector.tell(changes[:70])
    began = time.monotonic()
    rig.wait_for(lambda: asked(collector) == 1, 10, 0.05)
    assert 2.5 < time.monotonic() - began < 5
    assert collector.metrics()["reconnects_total"] == 1
    assert collector.process.poll() is None
    # the new proxy sends the past again, in halves, and what is new
    collector.send(half for c in changes[:70] for half in c.halves())
    collector.tell(changes[70:])
    collector_rig.wait_rows(empty, changes, 10)
    began = time.monotonic()
    rig.wait_for(lambda: asked(collector) == 2, 10, 0.05)
    assert time.monotonic() - began < 5, "and the next silence is treated like the first"
    assert "try 2 of" not in collector.log.read_text()
    collector.kill()


def test_collector_a_pause_of_15_seconds_does_nothing(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, faster=5)  # 15 s are 3, the limit is 6
    collector.wait_up(empty)
    for turn in range(2):
        collector.tell([Change(7_000_000 + turn, 7, collector_rig.now_ms())])
        time.sleep(3)
    assert asked(collector) == 0 and collector.metrics()["reconnects_total"] == 0
    collector.kill()


def test_collector_that_has_heard_nothing_yet_waits_longer(image, empty, tmp_path):
    began = time.monotonic()
    collector = collector_rig.Collector(image, empty, tmp_path, faster=20)  # 60 s are 3, 30 s would be 1.5
    rig.wait_for(lambda: asked(collector) == 1, 20, 0.05)
    assert 3 <= time.monotonic() - began < 7, "from its start, which is a moment after ours"
    collector.kill()


def test_collector_after_five_proxies_in_vain_writes_what_waits_and_ends_with_1(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, faster=20)  # 1.5 s, then 3 s for each of the five
    collector.wait_up(empty)
    lock = empty.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    changes = collector_rig.lives(20)
    began = time.monotonic()
    collector.tell(changes)
    rig.wait_for(lambda: "ending once the database has taken" in collector.log.read_text(), 40, 0.05)
    assert 14 < time.monotonic() - began < 22
    assert asked(collector) == 5
    time.sleep(1)
    assert collector.process.poll() is None, "it does not throw away what waits"
    lock.rollback()
    lock.close()
    assert collector.process.wait(20) == 1
    assert collector_rig.rows(empty) == {c.row() for c in changes}
