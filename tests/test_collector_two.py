"""Two collectors run side by side: the same table as one would make, and neither gets in the other's way."""

from __future__ import annotations

import time

import collector_rig
import rig
from collector_rig import Change


def start_two(image, server, empty, tmp_path, **how):
    both = [collector_rig.Collector(image, empty, tmp_path, name, **how) for name in ("one", "other")]  # they create the table at once
    for collector in both:
        collector.wait_up(empty)
    time.sleep(1)  # both have been at the table by then
    assert not complaints(server)
    assert all(c.metrics()["writes_failed_total"] == 0 for c in both)
    return both


def complaints(server) -> list[str]:
    return [line for line in (server.root / "log").read_text().splitlines() if "ERROR:" in line or "deadlock" in line]


def test_two_collectors_make_the_table_of_one_and_never_lock_each_other_out(image, server, empty, tmp_path):
    one, other = start_two(image, server, empty, tmp_path)
    expected = []
    for turn in range(5):
        # Held up by a lock, both have 5,000 waiting when it is let go, and write the same ones at once.
        changes = collector_rig.lives(1000, first_job=7_000_000 + 1000 * turn)[:5001]
        expected += changes
        lock = empty.connect()
        lock.autocommit = False
        lock.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
        for collector in (one, other):
            collector.tell(changes[:1])  # which the writer takes, and waits with
        rig.wait_for(lambda: empty.rows("SELECT count(*) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'")[0][0] == 2, 10, 0.05)
        one.tell(changes[1:])
        other.tell(reversed(changes[1:]))
        for collector in (one, other):
            rig.wait_for(lambda: collector.metrics()["changes_waiting"] == len(changes), 10, 0.05)
        lock.rollback()
        lock.close()
        collector_rig.wait_rows(empty, expected, 20)
        for collector in (one, other):
            rig.wait_for(lambda: collector.metrics()["changes_waiting"] == 0, 20)
        assert not complaints(server)
    assert one.metrics()["rows_written_total"] + other.metrics()["rows_written_total"] == len(expected)
    for collector in (one, other):
        collector.kill()


def test_two_collectors_make_the_partitions_they_need_at_the_same_moment(image, server, empty, tmp_path):
    one, other = start_two(image, server, empty, tmp_path)
    day = 86_400_000
    midnight = (collector_rig.now_ms() // day - 3) * day  # a day that neither has seen
    changes = [Change(7_000_000 + i, 7, midnight - 50 + i) for i in range(100)]
    one.tell(changes)
    other.tell(reversed(changes))
    collector_rig.wait_rows(empty, changes, 10)
    rig.wait_for(lambda: all(c.metrics()["rows_written_total"] + c.metrics()["rows_repeated_total"] == len(changes) for c in (one, other)), 10)
    assert empty.rows("SELECT count(DISTINCT tableoid) FROM job_status_changes") == [(2,)]
    assert not complaints(server)
    for collector in (one, other):
        collector.kill()
