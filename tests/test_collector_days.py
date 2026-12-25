"""One partition a day, and old days are dropped whole."""

from __future__ import annotations

import time

import collector_rig
import rig
from collector_rig import Change

DAY = 86_400_000


def name(ms: int) -> str:
    return "job_status_changes_" + time.strftime("%Y%m%d", time.gmtime(ms // 1000))


def days(db) -> set[str]:
    return {p for (p,) in db.rows("SELECT inhrelid::regclass::text FROM pg_inherits WHERE inhparent = 'job_status_changes'::regclass")}


def old_and_young(image, empty, tmp_path) -> tuple[list[Change], int]:
    """A table with changes of 10, 8, 6 days ago and of now, written by a collector that keeps everything."""
    now = collector_rig.now_ms()
    changes = [Change(7_000_000 + age, 15, now - age * DAY) for age in (10, 8, 6, 0)]
    keeper = collector_rig.Collector(image, empty, tmp_path, "keeper", env={"KEEP_DAYS": "0"})
    keeper.wait_up(empty)
    keeper.tell(changes)
    collector_rig.wait_rows(empty, changes, 10)
    time.sleep(1)
    assert keeper.metrics()["partitions_dropped_total"] == 0 and {name(c.ms) for c in changes} <= days(empty), "0: everything is kept"
    keeper.kill()
    return changes, now


def test_collector_drops_old_days_and_keeps_young_ones(image, empty, tmp_path):
    changes, now = old_and_young(image, empty, tmp_path)
    collector = collector_rig.Collector(image, empty, tmp_path)  # 7 days
    rig.wait_for(lambda: collector.status("healthz") == 200 and collector.metrics()["partitions_dropped_total"] == 2, 30)
    assert collector_rig.rows(empty) == {c.row() for c in changes[2:]}
    assert {name(now - 10 * DAY), name(now - 8 * DAY)}.isdisjoint(days(empty)) and name(now - 6 * DAY) in days(empty)
    assert empty.rows("SELECT to_regclass(%s) IS NULL AND to_regclass(%s) IS NULL", (name(now - 10 * DAY), name(now - 8 * DAY))) == [(True,)]
    # a change of a dropped day must not bring it back
    collector.tell([Change(7_000_100, 15, now - 9 * DAY)])
    rig.wait_for(lambda: collector.metrics()['changes_refused_total{reason="too_old"}'] == 1, 10)
    assert name(now - 9 * DAY) not in days(empty)
    collector.kill()


def test_collector_is_not_held_up_by_a_reader_of_an_old_day_and_drops_it_later(image, server, empty, tmp_path):
    changes, now = old_and_young(image, empty, tmp_path)
    reader = empty.connect()
    reader.autocommit = False
    reader.cursor().execute(f"SELECT count(*) FROM {name(now - 10 * DAY)}")  # the transaction holds it
    # 240 times faster: the hourly round comes every 15 s
    collector = collector_rig.Collector(image, empty, tmp_path, faster=240, env={"SILENCE_SECONDS": "86400"})
    young = Change(7_000_100, 15, collector_rig.now_ms())
    collector.tell([young])
    collector_rig.wait_rows(empty, [c for c in changes if c.ms != now - 8 * DAY] + [young], 20)  # the other old day goes
    began = time.monotonic()
    for turn in range(10):
        more = Change(7_000_200 + turn, 15, collector_rig.now_ms())
        collector.tell([more])
        rig.wait_for(lambda: more.row() in collector_rig.rows(empty), 3, 0.05)
    assert time.monotonic() - began < 5, "the reader holds up nothing"
    assert name(now - 10 * DAY) in days(empty)
    assert "is in use, dropped another time" in collector.log.read_text()
    reader.rollback()
    reader.close()
    rig.wait_for(lambda: name(now - 10 * DAY) not in days(empty), 30)
    assert not [line for line in (server.root / "log").read_text().splitlines() if "deadlock" in line]
    collector.kill()


def test_collector_makes_a_partition_anew_that_someone_has_dropped(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    then = collector_rig.now_ms() - 3 * DAY
    collector.tell([Change(7_000_001, 15, then)])
    collector_rig.wait_rows(empty, [Change(7_000_001, 15, then)], 10)
    empty.execute(f"DROP TABLE {name(then)}")
    collector.tell([Change(7_000_002, 15, then)])  # alone in its batch: nothing to halve
    collector_rig.wait_rows(empty, [Change(7_000_002, 15, then)], 10)
    assert collector.metrics()['changes_refused_total{reason="by_database"}'] == 0
    collector.kill()


def test_collector_goes_on_writing_when_a_day_cannot_be_dropped_or_is_none(image, empty, tmp_path):
    changes, now = old_and_young(image, empty, tmp_path)
    empty.execute(f"CREATE VIEW somebodys AS SELECT * FROM {name(now - 10 * DAY)}")  # DROP then fails, and not for a lock
    # a partition of eight digits that are no date
    empty.execute("CREATE TABLE job_status_changes_20269999 PARTITION OF job_status_changes FOR VALUES FROM ('2001-01-01') TO ('2001-01-02')")
    collector = collector_rig.Collector(image, empty, tmp_path)
    rig.wait_for(lambda: collector.status("healthz") == 200 and collector.metrics()["partitions_dropped_total"] == 1, 30)  # the other old day
    young = Change(7_000_100, 15, collector_rig.now_ms())
    collector.tell([young])
    rig.wait_for(lambda: young.row() in collector_rig.rows(empty), 10)
    assert collector.process.poll() is None and collector.metrics()["writes_failed_total"] == 0
    assert "cannot be dropped" in collector.log.read_text()
    assert {name(now - 10 * DAY), "job_status_changes_20269999"} <= days(empty)
    collector.kill()
