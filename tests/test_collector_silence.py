"""Silence is the only sign of a lost subscription. Only a change newer than all before breaks it, and the table tells
whether the other collector hears."""

from __future__ import annotations

import time

import collector_rig
import rig
from collector_rig import Change

ASKS = "the test source is asked for another proxy"


def asked(collector) -> int:
    return collector.log.read_text().count(ASKS) if collector.log.exists() else 0


def two(image, empty, tmp_path, faster: float):
    both = [collector_rig.Collector(image, empty, tmp_path, name, faster=faster, options=[f"-Dcollector.seed={seed}"]) for seed, name in ((1, "one"), (2, "other"))]
    for collector in both:
        collector.wait_up(empty)
    return both


def test_collector_that_is_deaf_while_the_other_one_hears_asks_at_once(image, empty, tmp_path):
    # twenty times faster: 30 s of silence are 1.5, the minute between two tries is 3, the 2 to 4 minutes are 6 to 12
    one, other = two(image, empty, tmp_path, 20)
    first = Change(7_000_000, 7, collector_rig.now_ms())
    one.tell([first])
    other.tell([first])
    began = time.monotonic()
    turn = 0
    while not asked(other):
        assert time.monotonic() - began < 5, "it waited as if nobody heard anything"
        turn += 1
        one.tell([Change(7_000_000 + turn, 7, collector_rig.now_ms())])
        time.sleep(0.2)
    assert time.monotonic() - began > 1.4
    # the past that comes with the new proxy is not heard: it stays deaf, and asks again
    stamp = other.metrics()["last_change_timestamp_seconds"]
    other.send(half for c in [first, Change(7_000_001, 7, collector_rig.now_ms() - 100)] for half in c.halves())
    again = time.monotonic()
    while asked(other) < 2:
        assert time.monotonic() - again < 6
        turn += 1
        one.tell([Change(7_000_000 + turn, 7, collector_rig.now_ms())])
        time.sleep(0.2)
    assert other.metrics()["last_change_timestamp_seconds"] == stamp
    assert asked(one) == 0 and other.metrics()["reconnects_total"] == asked(other)
    one.kill()
    other.kill()


def test_collector_two_that_hear_nothing_wait_for_minutes_and_not_for_the_same_ones(image, empty, tmp_path):
    one, other = two(image, empty, tmp_path, 20)
    change = Change(7_000_000, 7, collector_rig.now_ms())
    one.tell([change])
    other.tell([change])
    began = time.monotonic()
    at = {}
    while len(at) < 2:
        assert time.monotonic() - began < 20
        for name, collector in (("one", one), ("other", other)):
            if name not in at and asked(collector):
                at[name] = time.monotonic() - began
        time.sleep(0.05)
    assert min(at.values()) > 5, "nothing newer in the table: CERN is silent, or both are deaf"
    assert abs(at["one"] - at["other"]) > 5 / 20, at
    one.kill()
    other.kill()


def test_collector_a_pause_of_15_seconds_does_nothing(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, faster=5)  # 15 s are 3, the limit is 6
    collector.wait_up(empty)
    for turn in range(2):
        collector.tell([Change(7_000_000 + turn, 7, collector_rig.now_ms())])
        time.sleep(3)
    assert asked(collector) == 0 and collector.metrics()["reconnects_total"] == 0
    collector.kill()


def test_collector_after_a_quarter_of_an_hour_of_silence_writes_what_waits_and_ends_with_1(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, faster=100)  # 2 to 4 minutes are 1.2 to 2.4 s, 15 to 20 are 9 to 12
    collector.wait_up(empty)
    lock = empty.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    changes = collector_rig.lives(20)
    began = time.monotonic()
    collector.tell(changes)
    rig.wait_for(lambda: "ending once everything is written" in collector.log.read_text(), 30, 0.05)
    assert 8.5 < time.monotonic() - began < 14
    assert asked(collector) >= 3
    time.sleep(1)
    assert collector.process.poll() is None, "it does not throw away what waits"
    lock.rollback()
    lock.close()
    assert collector.process.wait(20) == 1
    assert collector_rig.rows(empty) == {c.row() for c in changes}
