"""What cannot be right is counted and left out, and never in the way of the rest."""

from __future__ import annotations

import collector_rig
import rig
from collector_rig import Change


def test_collector_counts_wrong_values_and_writes_the_rest(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path, faster=10, env={"SILENCE_SECONDS": "3600"})
    collector.wait_up(empty)
    now = collector_rig.now_ms()
    wrong = ["null", f"{now}\twn1.example\tsomething=1", f"{now}\twn1.example"]
    wrong += [Change(job, 7, now).line() for job in (0, -3, 1.5, "NaN", "Infinity", 1e300)]  # as Java reads them
    wrong += [Change(7_000_000, status, now).line() for status in (7.5, "NaN", 1e12)]
    wrong += [Change(7_000_000, 7, ms).line() for ms in (0, 1_577_836_799_999, now + 2 * 3_600_000)]
    wrong += [Change(-1, 7, now).halves()[0], Change(7_000_000, 7.5, now).halves()[1]]
    late = now - 8 * 86_400_000
    # of the past, the oldest millisecond is left out before its age is looked at
    too_old = [Change(7_000_001, 7, late).line(), *Change(7_000_009, 7, late - 1).halves(), *Change(7_000_002, 7, late).halves()]
    elsewhere = f"{Change(7_000_010, 7, now).line()}\tcluster=ALICE::Some::Site_Jobs"
    good = [Change(7_000_003, 7, now), Change(7_000_004, 15, now + 1_800_000), Change(7_000_005, 7, now - 6 * 86_400_000)]
    collector.send(wrong + too_old + [elsewhere] + [c.line() for c in good])
    # numbers without a name
    collector.send([Change(7_000_006, 99, now).line(), Change(7_000_007, 0, now).line(), Change(7_000_008, -100, now).line()])
    unknown = {(7_000_006, "UNKNOWN_99", now, "wn1.example"), (7_000_007, "UNKNOWN_0", now, "wn1.example"), (7_000_008, "UNKNOWN_-100", now, "wn1.example")}
    expected = {c.row() for c in good} | unknown
    rig.wait_for(lambda: collector_rig.rows(empty) == expected and collector.metrics()['changes_refused_total{reason="too_old"}'] == 2, 10)
    metrics = collector.metrics()
    assert metrics['changes_refused_total{reason="malformed"}'] == len(wrong)
    assert metrics['changes_refused_total{reason="other_cluster"}'] == 1 and metrics['changes_refused_total{reason="ambiguous"}'] == 1
    assert metrics['changes_total{status="UNKNOWN"}'] == 3
    assert collector.log.read_text().count("refused, malformed") == 10, "the first few only"
    assert collector.process.poll() is None
    collector.kill()


def test_collector_writes_the_others_when_the_database_refuses_a_row(image, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    empty.execute("ALTER TABLE job_status_changes ADD CONSTRAINT not_this CHECK (job_id <> 7000500)")
    changes = [Change(7_000_000 + i, 7, collector_rig.now_ms() - 1000 + i) for i in range(1000)]
    zero_byte = Change(7_001_000, 7, collector_rig.now_ms(), "wn\x00.example")  # PostgreSQL takes no such text
    collector.tell(changes + [zero_byte])
    collector_rig.wait_rows(empty, [c for c in changes if c.job != 7_000_500], 20)
    rig.wait_for(lambda: collector.metrics()['changes_refused_total{reason="by_database"}'] == 2, 20)
    assert "refuses a change of job 7000500" in collector.log.read_text()
    collector.tell([Change(7_002_000, 7, collector_rig.now_ms())])
    rig.wait_for(lambda: collector.metrics()["changes_waiting"] == 0, 10)
    assert len(collector_rig.rows(empty)) == len(changes)
    collector.kill()


def test_collector_keeps_a_batch_of_which_the_database_refuses_every_row_and_sees_it_soon(image, server, empty, tmp_path):
    collector = collector_rig.Collector(image, empty, tmp_path)
    collector.wait_up(empty)
    empty.execute("ALTER TABLE job_status_changes ADD CONSTRAINT none CHECK (job_id < 0)")  # the table's fault, not the rows'
    changes = [Change(7_000_000 + i, 7, collector_rig.now_ms() - 2000 + i) for i in range(1000)]
    collector.tell(changes)
    rig.wait_for(lambda: collector.metrics()["writes_failed_total"] >= 2, 15)
    refusals = (server.root / "log").read_text().count("violates check constraint")
    tries = collector.metrics()["writes_failed_total"]
    assert refusals <= 60 * (tries + 1), "some 30 statements show it, not two thousand"
    assert collector.metrics()["changes_waiting"] == 1000 and collector.metrics()['changes_refused_total{reason="by_database"}'] == 0
    empty.execute("ALTER TABLE job_status_changes DROP CONSTRAINT none")
    collector_rig.wait_rows(empty, changes, 30)
    collector.kill()
