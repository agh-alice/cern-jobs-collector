"""Killed at any moment and started again, a collector gets the last changes once more, as the history has them."""

from __future__ import annotations

import collector_rig
import rig


def test_collector_killed_in_the_middle_and_started_again_gives_the_same_table(image, empty, tmp_path):
    changes = collector_rig.lives(3000)
    first = collector_rig.Collector(image, empty, tmp_path, "first")
    first.wait_up(empty)
    first.tell(changes[:9000])
    rig.wait_for(lambda: collector_rig.has_table(empty) and len(collector_rig.rows(empty)) == 9000, 20)
    lock = empty.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    first.tell(changes[9000:12000])
    rig.wait_for(lambda: first.total("changes_total") == 12000, 10, 0.05)
    rig.wait_for(lambda: empty.rows("SELECT count(*) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'")[0][0] == 1, 10, 0.05)
    first.kill()  # in the middle of a write
    # or the server would finish that write once it may, although nobody is left to hear of it
    empty.execute("SELECT pg_terminate_backend(pid, 10000) FROM pg_stat_activity WHERE application_name = 'jobs-collector'")
    lock.rollback()
    lock.close()
    assert len(collector_rig.rows(empty)) == 9000

    # While it was away, more happened. The history has the last 5,000, job and status apart; then what is new comes whole.
    second = collector_rig.Collector(image, empty, tmp_path, "second")
    past = changes[8000:13000]  # 1,000 of them were written before
    second.send(half for c in past for half in c.halves())
    second.tell(changes[13000:])
    collector_rig.wait_rows(empty, changes, 30)
    rig.wait_for(lambda: second.metrics()["rows_repeated_total"] == 999, 10)  # not the oldest one
    # the oldest millisecond of the past, which the first one had written
    assert second.total("changes_refused_total") == second.metrics()['changes_refused_total{reason="ambiguous"}'] == 1
    second.kill()
