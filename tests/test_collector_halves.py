"""The past of a subscription has the job and the status in results of their own, with the same time, node and farm. They
are joined once the whole past is there, and only where there is nothing to guess."""

from __future__ import annotations

import time

import collector_rig
import rig
from collector_rig import Change

AMBIGUOUS = 'changes_refused_total{reason="ambiguous"}'


def farm(half: str, name: str) -> str:
    return f"{half}\tfarm={name}"


def test_collector_joins_halves_in_any_order_and_guesses_nothing(image, empty, tmp_path):
    # ten times faster: the past is all there after 0.3 s without a half
    collector = collector_rig.Collector(image, empty, tmp_path, faster=10, env={"SILENCE_SECONDS": "3600"})
    collector.wait_up(empty)
    now = collector_rig.now_ms()
    one_each = collector_rig.lives(100, begin=now - 5000)  # where the oldest millisecond is, the 5,000 are cut off
    halves = [half for c in one_each for half in c.halves()]
    # two jobs on one host in the same millisecond: whose status is whose cannot be told, even if both have the same
    two = [Change(1001, 7, now, "wn.example"), Change(1002, 15, now, "wn.example")]
    same = [Change(1003, 10, now - 1, "NO_SITE"), Change(1004, 10, now - 1, "NO_SITE")]
    # a live result, whole, between the halves of the two, with their time and node
    live = Change(1005, 11, now, "wn.example")
    lonely = [Change(1006, 7, now - 2, "wn.example").halves()[0], Change(1007, 7, now - 3, "wn.example").halves()[1]]
    # the job from one farm and the status from another one are not the two halves of one change
    apart = Change(1008, 7, now - 4, "wn.example")
    lonely += [apart.halves()[0], farm(apart.halves()[1], "other")]
    mixed = collector_rig.shuffled(halves + lonely + [h for c in same for h in c.halves()], 3)
    collector.send([two[0].halves()[0], two[1].halves()[0], live.line(), *mixed, two[1].halves()[1], two[0].halves()[1]])
    expected = one_each[1:] + [live]
    collector_rig.wait_rows(empty, expected, 10)
    rig.wait_for(lambda: collector.metrics()[AMBIGUOUS] == 1 + 2 + 2 + 2 + 2, 10)
    assert collector.metrics()['changes_refused_total{reason="malformed"}'] == 0
    assert collector_rig.rows(empty) == {c.row() for c in expected}
    collector.kill()


def test_collector_joins_nothing_before_the_past_is_all_there(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, faster=10, env={"SILENCE_SECONDS": "3600"})
    collector.wait_up(empty)
    now = collector_rig.now_ms()
    oldest, one, other = Change(1000, 7, now - 100), Change(1001, 7, now - 50), Change(1002, 15, now - 50)
    # the number of one job and the status of the other come first: joined at once they would be a wrong row for ever
    collector.send([*oldest.halves(), one.halves()[0], other.halves()[1]])
    between = [Change(2000 + i, 7, now - 40 + i) for i in range(10)]
    for c in between:
        time.sleep(0.1)  # longer in all than the 0.3 s of quiet
        collector.send(c.halves())
    collector.send([one.halves()[1], other.halves()[0]])
    collector_rig.wait_rows(empty, between, 10)
    rig.wait_for(lambda: collector.metrics()[AMBIGUOUS] == 3, 10)  # the oldest, and the two
    collector.kill()


def test_collector_does_not_wait_for_ever_for_a_past_that_does_not_end(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, faster=10, env={"SILENCE_SECONDS": "3600"})  # 30 s are 3
    collector.wait_up(empty)
    began = time.monotonic()
    while time.monotonic() - began < 5:
        collector.send(Change(int((time.monotonic() - began) * 1000) + 1, 7, collector_rig.now_ms()).halves())
        if collector_rig.rows(empty):
            break
        time.sleep(0.1)
    assert 2.5 < time.monotonic() - began < 5 and collector_rig.rows(empty)
    collector.kill()


def test_collector_refuses_a_key_whole_when_there_was_no_room_for_one_of_its_halves(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, env={"SILENCE_SECONDS": "3600"})
    collector.wait_up(empty)
    now = collector_rig.now_ms()
    oldest = Change(1000, 7, now - 100)
    filling = [Change(2_000_000 + i, 7, now - 50, f"wn{i}.example").halves()[0] for i in range(99_996)]
    one, other = Change(1001, 7, now - 10), Change(1002, 15, now - 10)
    # with these the room is full: one job's number and another one's status are in, their own halves are not
    collector.send([*oldest.halves(), *filling, one.halves()[0], other.halves()[1], other.halves()[0], one.halves()[1]])
    rig.wait_for(lambda: collector.metrics()[AMBIGUOUS] >= 99_996, 60)
    assert not collector_rig.rows(empty) and collector.metrics()["changes_waiting"] == 0
    collector.kill()
