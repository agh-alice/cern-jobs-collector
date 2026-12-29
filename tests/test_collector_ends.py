"""How the collector ends: SIGTERM."""

from __future__ import annotations

import time

import collector_rig
import pytest
import receiver
import rig
from collector_rig import Change
from test_paths import on


@pytest.fixture(params=["without paths", "with paths that stall"])
def paths(request):
    """The variables of the collector: none, or paths to a receiver that sends the head of an answer and then nothing."""
    if request.param == "without paths":
        yield {}
        return
    stalls = receiver.Receiver("stall")
    yield on(stalls, OTEL_BSP_EXPORT_TIMEOUT="500")
    stalls.stop()


def test_collector_sigterm_writes_everything_received_and_ends_well(image, empty, tmp_path, paths):
    collector = collector_rig.Collector(image, empty, tmp_path, env=paths)
    collector.wait_up(empty)
    changes = collector_rig.lives(3000)
    now = collector_rig.now_ms()
    older, half = Change(1000, 10, now - 1), Change(1001, 10, now)  # in halves; the oldest of a past is left out
    other = empty.connect()
    other.autocommit = False
    other.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    collector.tell(changes)
    collector.send([*older.halves(), *half.halves()])
    rig.wait_for(lambda: collector.total("changes_total") == len(changes) + 1, 30)  # joined once the past is all there
    collector.process.terminate()
    time.sleep(3)
    assert collector.process.poll() is None, "what it has received is not in the table yet"
    other.rollback()
    other.close()
    assert collector.process.wait(20) == 0
    assert collector_rig.rows(empty) == {c.row() for c in changes + [half]}


@pytest.mark.parametrize("database", ["away", "never there"])
def test_collector_sigterm_without_a_database_gives_up_after_a_while_and_says_so(image, empty, server, tmp_path, database, paths):
    env = paths | ({"POSTGRES_PORT": str(rig.free_port())} if database == "never there" else {})
    collector = collector_rig.Collector(image, empty, tmp_path, env=env, faster=4)  # 20 s are 5
    rig.wait_for(lambda: collector.status("healthz") == 200, 30, 0.05)
    if database == "away":
        rig.wait_for(lambda: collector_rig.has_table(empty), 10)
        server.stop()
    collector.tell(collector_rig.lives(10))
    rig.wait_for(lambda: collector.total("changes_total") == 70, 10)
    assert collector.status("readyz") == 503 or database == "away"  # away for less than 30 s still counts as reached
    began = time.monotonic()
    assert collector.terminate(20) == 1, "something had to be left"
    assert 4 < time.monotonic() - began < 10
    assert "changes that the database has not taken" in collector.log.read_text()
    if database == "away":
        server._serve()  # for the fixture, which stops it
        empty._conn = None


def test_collector_sigterm_waits_for_what_is_being_written_again(image, empty, tmp_path, paths):
    collector = collector_rig.Collector(image, empty, tmp_path, env=paths)
    collector.wait_up(empty)
    changes = collector_rig.lives(100)
    collector.tell(changes)
    collector_rig.wait_rows(empty, changes, 10)
    other = empty.connect()
    other.autocommit = False
    other.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    empty.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'jobs-collector'")
    # nothing waits, but what was committed is being written again: a replica that took over might not have it
    rig.wait_for(lambda: empty.rows("SELECT count(*) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'")[0][0] == 1, 15, 0.05)
    collector.process.terminate()
    time.sleep(2)
    assert collector.process.poll() is None
    other.rollback()
    other.close()
    assert collector.process.wait(20) == 0
    assert "written again after the break: 700 changes, 0 of their rows had been missing" in collector.log.read_text()


def test_collector_sigterm_wakes_a_writer_that_waits_for_its_next_try(image, server, empty, tmp_path, paths):
    collector = collector_rig.Collector(image, empty, tmp_path, env=paths)
    collector.wait_up(empty)
    server.stop()
    changes = collector_rig.lives(10)
    collector.tell(changes)
    rig.wait_for(lambda: collector.metrics()["writes_failed_total"] >= 4, 30)  # it waits 8 s now
    server._serve()
    empty._conn = None
    began = time.monotonic()
    assert collector.terminate(20) == 0
    assert time.monotonic() - began < 5
    assert collector_rig.rows(empty) == {c.row() for c in changes}
