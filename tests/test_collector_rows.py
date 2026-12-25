"""From results to rows of job_status_changes, when nothing is wrong."""

from __future__ import annotations

import time

import collector_rig
import rig
from collector_rig import Change


def test_a_collector_change_becomes_a_row_within_3_seconds(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    now = collector_rig.now_ms()
    changes = [Change(7_000_001, 7, now - 3, "wn1.example"), Change(7_000_002, 15, now - 2, "NO_SITE"), Change(7_000_003, -3, now - 1, "")]
    collector.tell(changes)
    collector_rig.wait_rows(empty, changes, 3)
    assert {row[3] for row in collector_rig.rows(empty)} == {"wn1.example", None}
    assert empty.rows("SELECT status_id, status FROM job_status_changes ORDER BY job_id") == [(7, "STARTED"), (15, "DONE"), (-3, "ERROR_E")]
    rig.wait_for(lambda: collector.status("readyz") == 200, 5)
    collector.kill()


def test_collector_repeats_and_any_order_give_the_same_table_and_no_row_is_updated(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    changes = collector_rig.lives(300)
    collector.tell(collector_rig.shuffled(changes, 1) + changes[:500])
    collector_rig.wait_rows(empty, changes, 15)
    written = empty.rows("SELECT tableoid, ctid, xmin, seq, written_at FROM job_status_changes ORDER BY 1, 2")
    repeated = collector.metrics()["rows_repeated_total"]
    collector.tell(collector_rig.shuffled(changes, 2))
    rig.wait_for(lambda: collector.metrics()["rows_repeated_total"] == repeated + len(changes), 15)
    assert empty.rows("SELECT tableoid, ctid, xmin, seq, written_at FROM job_status_changes ORDER BY 1, 2") == written
    time.sleep(2)  # the server's statistics are a moment behind
    assert empty.rows("SELECT coalesce(sum(n_tup_upd + n_tup_del), 0) FROM pg_stat_user_tables WHERE relname LIKE 'job_status_changes%'")[0][0] == 0
    metrics = collector.metrics()
    assert metrics["rows_written_total"] == len(changes)
    assert collector.total("changes_total") == 2 * len(changes) + 500
    collector.kill()


def test_collector_table_is_partitioned_by_day_and_documented(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    day = 86_400_000
    midnight = collector_rig.now_ms() // day * day  # of today, UTC
    changes = [Change(7_000_001, 7, midnight - 1), Change(7_000_002, 7, midnight), Change(7_000_003, 7, midnight - 3 * day)]
    collector.tell(changes)
    collector_rig.wait_rows(empty, changes, 5)
    where = dict(empty.rows("SELECT job_id, tableoid::regclass::text FROM job_status_changes"))
    name = lambda ms: "job_status_changes_" + time.strftime("%Y%m%d", time.gmtime(ms // 1000))  # noqa: E731
    assert where == {c.job: name(c.ms) for c in changes}
    partitions = {p for (p,) in empty.rows("SELECT inhrelid::regclass::text FROM pg_inherits WHERE inhparent = 'job_status_changes'::regclass")}
    assert {name(midnight), name(midnight + day), name(midnight - day)} <= partitions, "tomorrow's is made ahead"
    assert empty.rows("SELECT obj_description('job_status_changes'::regclass) IS NOT NULL") == [(True,)]
    undocumented = empty.rows("SELECT attname FROM pg_attribute WHERE attrelid = 'job_status_changes'::regclass AND attnum > 0 AND col_description(attrelid, attnum) IS NULL")
    assert not undocumented
    collector.kill()


def test_collector_keys_a_row_by_cerns_number_of_the_status_not_by_its_name(image, empty, tmp_path):
    # a library that knows more names must not write a second row for the same change
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    rig.wait_for(lambda: empty.rows("SELECT count(*) FROM pg_inherits WHERE inhparent = 'job_status_changes'::regclass")[0][0] == 2, 10)  # today and tomorrow
    change = Change(7_000_001, 15, collector_rig.now_ms())
    empty.execute("INSERT INTO job_status_changes (job_id, status_id, status, status_time) VALUES (%s, 15, 'A_NEWER_NAME', to_timestamp(%s / 1000.0))", (change.job, change.ms))
    collector.tell([change])
    rig.wait_for(lambda: collector.metrics()["rows_repeated_total"] == 1, 10)
    assert empty.rows("SELECT status FROM job_status_changes") == [("A_NEWER_NAME",)]
    collector.kill()
