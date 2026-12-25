"""The history of a subscription has the job and the status in results of their own, with the same time and node. They are
joined where there is nothing to guess."""

from __future__ import annotations

import collector_rig
import rig
from collector_rig import Change


def test_collector_joins_halves_in_any_order_and_guesses_nothing(image, empty, tmp_path):
    # ten times faster: a key is quiet after 0.3 s, a half alone is given up after 3 s
    collector = collector_rig.Collector(image, empty, tmp_path, faster=10, env={"SILENCE_SECONDS": "3600"})
    collector.wait_up(empty)
    now = collector_rig.now_ms()
    one_each = collector_rig.lives(100, begin=now - 5000)
    halves = [half for c in one_each for half in c.halves()]
    # two jobs on one host in the same millisecond with different statuses: whose is whose cannot be told
    two = [Change(1001, 7, now, "wn.example"), Change(1002, 15, now, "wn.example")]
    # with the same status it can
    same = [Change(1003, 10, now - 1, "NO_SITE"), Change(1004, 10, now - 1, "NO_SITE")]
    # a live result, whole, between the halves of the two, with their time and node
    live = Change(1005, 11, now, "wn.example")
    lonely = [Change(1006, 7, now - 2, "wn.example").halves()[0], Change(1007, 7, now - 3, "wn.example").halves()[1]]
    mixed = collector_rig.shuffled(halves + lonely + [h for c in same for h in c.halves()], 3)
    collector.send([two[0].halves()[0], two[1].halves()[0], live.line(), *mixed, two[1].halves()[1], two[0].halves()[1]])
    expected = one_each + same + [live]
    collector_rig.wait_rows(empty, expected, 10)
    ambiguous = 'changes_refused_total{reason="ambiguous"}'
    rig.wait_for(lambda: collector.metrics()[ambiguous] == 4, 10)  # the two, and the two halves without a partner
    assert collector.metrics()['changes_refused_total{reason="malformed"}'] == 0
    assert collector_rig.rows(empty) == {c.row() for c in expected}

    # a status that comes late, but in time, still finds its job
    late = Change(1008, 7, now - 4)
    collector.send([late.halves()[0]])
    rig.wait_for(lambda: collector.metrics()["changes_waiting"] == 0, 5)
    collector.send([late.halves()[1]])
    collector_rig.wait_rows(empty, expected + [late], 10)
    assert collector.metrics()[ambiguous] == 4
    collector.kill()
