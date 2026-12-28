"""With JOB_INFO=on the jobs that run get their rows in job_info, in one statement with their changes; and the changes never
wait for that table (src/JobInfo.java)."""

from __future__ import annotations

import contextlib
import time

import collector_rig
import pytest
import rig
from collector_rig import Change

ON = {"JOB_INFO": "on", "SILENCE_SECONDS": "3600"}


def start(image, db, work, name: str = "collector", options=(), **env) -> collector_rig.Collector:
    collector = collector_rig.Collector(image, db, work, name, env={**ON, **env}, options=options)
    collector.wait_up(db)
    return collector


def life(job: int, *steps: tuple[int, str], begin: int | None = None) -> list[Change]:
    """Changes of one job, a millisecond apart: (status, node)."""
    begin = collector_rig.now_ms() - 10_000 if begin is None else begin
    return [Change(job, status, begin + i, node) for i, (status, node) in enumerate(steps)]


RAN = ((5, "NO_SITE"), (6, "wn1.example"), (7, "wn1.example"), (10, "wn1.example"), (11, "wn1.example"), (15, "wn1.example"))


def jobs(db) -> set[int]:
    return {job for (job,) in db.rows("SELECT job_id FROM job_info")}


def wait_jobs(db, expected, seconds: float = 20) -> None:
    rig.wait_for(lambda: jobs(db) == set(expected), seconds, 0.05)


def versions(db) -> list[tuple]:
    """Each row with the transaction that wrote it last."""
    return db.rows("SELECT job_id, xmin::text, last_update FROM job_info ORDER BY job_id")


def moved(db, job: int, since) -> bool:
    return db.rows("SELECT last_update FROM job_info WHERE job_id = %s", (job,))[0][0] > since


def test_collector_job_info_has_the_jobs_that_have_run(image, switched, tmp_path):
    collector = start(image, switched, tmp_path)
    ran = life(1, *RAN)
    killed_while_waiting = life(2, (5, "NO_SITE"), (-14, "NO_SITE"))
    only_assigned = life(3, (5, "NO_SITE"), (6, "wn1.example"))
    failed_on_a_host = life(4, (-3, "wn2.example"))  # its start not heard
    zombie = life(5, (-15, "wn2.example"))  # no final status, and it does not say that it has started
    changes = ran + killed_while_waiting + only_assigned + failed_on_a_host + zombie
    collector.tell(changes)
    collector_rig.wait_rows(switched, changes, 20)
    wait_jobs(switched, {1, 4})
    row = "SELECT site, status, jdl_set, trace_set, job_submit_timestamp, last_update > now() - interval '30 s' FROM job_info WHERE job_id = 1"
    assert switched.rows(row) == [(None, None, False, False, None, True)]

    # A job that has a row: every change moves last_update, also one that would give no row, as an end that names no host.
    since = switched.rows("SELECT now()::timestamp")[0][0]
    later = [Change(1, 5, collector_rig.now_ms(), "NO_SITE"), Change(4, -14, collector_rig.now_ms(), "NO_SITE"), Change(2, 5, collector_rig.now_ms(), "NO_SITE")]
    collector.tell(later)
    collector_rig.wait_rows(switched, changes + later, 20)
    rig.wait_for(lambda: moved(switched, 1, since) and moved(switched, 4, since), 10)
    assert jobs(switched) == {1, 4}
    metrics = collector.metrics()
    assert metrics["job_info_writes_failed_total"] == 0 and metrics["job_info_jobs_owed"] == 0 and metrics["job_info_rows_written_total"] >= 4
    collector.kill()


def test_collector_job_info_stays_as_it_is_without_the_switch(image, landing, tmp_path):
    collector = collector_rig.Collector(image, landing, tmp_path, env={"SILENCE_SECONDS": "3600"})
    collector.wait_up(landing)
    changes = life(1, *RAN)
    collector.tell(changes)
    collector_rig.wait_rows(landing, changes, 20)
    assert jobs(landing) == set()
    assert not [name for name in collector.metrics() if name.startswith("job_info")]
    collector.kill()


def test_collector_job_info_of_mlclient_gets_nothing_but_a_new_last_update(image, landing, tmp_path):
    """Both may run for a while: MLClient's row has a site, and the fetcher's marks."""
    landing.execute(
        "INSERT INTO job_info (job_id, site, jdl_set, trace_set, status, job_submit_timestamp, last_update) "
        "VALUES (1, 'CERN-MIRAGE', true, false, 'RUNNING', 1798000000, now() - interval '1 hour')"
    )
    collector = start(image, landing, tmp_path)
    since = landing.rows("SELECT now()::timestamp")[0][0]
    collector.tell(life(1, (15, "wn1.example")))
    rig.wait_for(lambda: moved(landing, 1, since), 20)
    assert landing.rows("SELECT site, jdl_set, trace_set, status, job_submit_timestamp FROM job_info") == [("CERN-MIRAGE", True, False, "RUNNING", 1798000000)]
    collector.kill()


def test_collector_job_info_is_touched_by_the_first_of_two_only(image, server, switched, tmp_path):
    one, other = (start(image, switched, tmp_path, name) for name in ("one", "other"))
    changes = collector_rig.lives(700)  # 4,900 changes: one batch
    lock = switched.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    for collector in (one, other):
        collector.tell(changes[:1])  # which the writer takes, and waits with
    rig.wait_for(lambda: switched.rows("SELECT count(*) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'")[0][0] == 2, 10, 0.05)
    one.tell(changes[1:])
    other.tell(reversed(changes[1:]))
    for collector in (one, other):
        rig.wait_for(lambda: collector.metrics()["changes_waiting"] == len(changes), 10, 0.05)
    lock.rollback()
    lock.close()
    collector_rig.wait_rows(switched, changes, 20)
    wait_jobs(switched, range(7_000_000, 7_000_700))
    for collector in (one, other):
        rig.wait_for(lambda: collector.metrics()["changes_waiting"] == 0, 20)
    written = lambda: one.metrics()["job_info_rows_written_total"] + other.metrics()["job_info_rows_written_total"]  # noqa: E731
    assert written() == 700

    # The same again, as after a new proxy or a failover: nothing is new, and no row is touched.
    before = versions(switched)
    for collector in (one, other):
        collector.tell(changes)
        rig.wait_for(lambda: collector.metrics()["rows_written_total"] + collector.metrics()["rows_repeated_total"] == 2 * len(changes), 20)
    assert versions(switched) == before and written() == 700
    assert not [line for line in (server.root / "log").read_text().splitlines() if "ERROR:" in line or "deadlock" in line]
    for collector in (one, other):
        assert collector.metrics()["job_info_writes_failed_total"] == 0
        collector.kill()


@pytest.mark.parametrize("held", [2, 7])
def test_collector_job_info_waiting_for_the_other_one_is_not_job_infos_fault(image, switched, tmp_path, held):
    """The other one has written the same changes and has not committed yet. After 5 s the statement is given up and tried
    again, as without job_info; either way job_info has not failed."""
    collector = start(image, switched, tmp_path)
    changes = collector_rig.lives(100)
    twin = switched.connect()
    twin.autocommit = False
    twin.cursor().execute(
        "INSERT INTO job_status_changes (job_id, status_id, status, status_time, host) SELECT job, id, status, to_timestamp(ms / 1000.0), host "
        "FROM unnest(%s::bigint[], %s::integer[], %s::text[], %s::bigint[], %s::text[]) c (job, id, status, ms, host)",
        ([c.job for c in changes], [c.status for c in changes], [c.row()[1] for c in changes], [c.ms for c in changes], [c.row()[3] for c in changes]),
    )
    twin.cursor().execute("INSERT INTO job_info (job_id) SELECT generate_series(7000000, 7000099)")
    collector.tell(changes)
    rig.wait_for(lambda: switched.rows("SELECT count(*) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'")[0][0] == 1, 10, 0.05)
    time.sleep(held)
    twin.commit()
    twin.close()
    theirs = versions(switched)
    rig.wait_for(lambda: collector.metrics()["rows_repeated_total"] == len(changes), 20)
    metrics = collector.metrics()
    assert metrics["job_info_writes_failed_total"] == 0 and metrics["job_info_jobs_owed"] == 0, collector.log.read_text()
    assert metrics["job_info_rows_written_total"] == 0 and versions(switched) == theirs
    assert (metrics["writes_failed_total"] == 0) == (held < 5)
    collector.kill()


def count(db, table: str) -> int:
    return db.rows(f"SELECT count(*) FROM {table}")[0][0]


def test_collector_job_info_both_write_hours_of_changes_at_once(image, server, switched, tmp_path):
    """The database was away, and both have the same 300,000 changes to write."""
    both = [start(image, switched, tmp_path, name) for name in ("one", "other")]
    server.stop()
    changes = collector_rig.lives(43_000)
    for collector in both:
        collector.tell(changes)
        rig.wait_for(lambda: collector.metrics()["changes_waiting"] == len(changes), 60)
    server._serve()
    switched.close()
    for collector in both:
        rig.wait_for(lambda: collector.metrics()["changes_waiting"] == 0, 180)
    assert count(switched, "job_status_changes") == len(changes) and count(switched, "job_info") == 43_000
    for collector in both:
        metrics = collector.metrics()
        assert metrics["job_info_writes_failed_total"] == 0 and metrics["job_info_jobs_owed"] == 0, collector.log.read_text()
        collector.kill()
    assert "deadlock" not in (server.root / "log").read_text()


def told_and_written(collector, db, job: int, seconds: float = 4) -> None:
    """A change of this job is in the table within these seconds: whatever job_info does."""
    change = Change(job, 7, collector_rig.now_ms())
    collector.tell([change])
    rig.wait_for(lambda: change.row() in collector_rig.rows(db), seconds, 0.05)


@contextlib.contextmanager
def held(db):
    """Somebody has job_info, in a way that lets nobody write."""
    lock = db.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_info IN EXCLUSIVE MODE")
    try:
        yield
    finally:
        lock.rollback()
        lock.close()


@contextlib.contextmanager
def gone(db):
    db.execute("ALTER TABLE job_info RENAME TO job_info_elsewhere")
    try:
        yield
    finally:
        db.execute("ALTER TABLE job_info_elsewhere RENAME TO job_info")


@contextlib.contextmanager
def not_ours(db):
    """The right to write it is taken away."""
    db.execute("REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON job_info FROM mon_user")
    try:
        yield
    finally:
        db.execute("GRANT INSERT, UPDATE ON job_info TO mon_user")


@pytest.mark.parametrize("trouble", [held, gone, not_ours])
def test_collector_job_info_that_cannot_be_written_holds_no_change_back_and_gets_the_jobs_later(image, switched, tmp_path, trouble):
    collector = start(image, switched, tmp_path)
    with trouble(switched):
        for turn in range(8):
            told_and_written(collector, switched, 7_000_000 + turn)
            time.sleep(0.5)
        metrics = collector.metrics()
        assert metrics["job_info_writes_failed_total"] >= 1 and metrics["job_info_jobs_owed"] == 8, collector.log.read_text()
        assert metrics["writes_failed_total"] == 0 and collector.total("changes_refused_total") == 0
    wait_jobs(switched, range(7_000_000, 7_000_008), 30)
    rig.wait_for(lambda: collector.metrics()["job_info_jobs_owed"] == 0, 10)
    log = collector.log.read_text()
    assert log.count("job_info is not written") == 1 and "job_info is written again" in log, log
    told_and_written(collector, switched, 7_000_100)  # and from now on with the changes, at once
    wait_jobs(switched, [*range(7_000_000, 7_000_008), 7_000_100], 3)
    collector.kill()


def test_collector_job_info_waits_until_its_site_may_be_null(image, landing, tmp_path):
    """MLClient's table, before the fetcher's first step has been at it: every row is refused, and no change is."""
    landing.execute("ALTER TABLE job_info ALTER COLUMN site SET NOT NULL")
    collector = start(image, landing, tmp_path)
    changes = collector_rig.lives(50)
    collector.tell(changes)
    collector_rig.wait_rows(landing, changes, 20)
    rig.wait_for(lambda: collector.metrics()["job_info_jobs_owed"] == 50, 10)
    assert collector.total("changes_refused_total") == 0 and jobs(landing) == set()
    rig.psql(landing, rig.INDEXES)
    wait_jobs(landing, range(7_000_000, 7_000_050), 30)
    collector.kill()


def test_collector_job_info_says_and_counts_what_it_has_no_room_to_remember(image, switched, tmp_path):
    collector = start(image, switched, tmp_path, options=["-Dcollector.mostOwed=10"])
    with held(switched):
        changes = life(1, *RAN) + [c for c in collector_rig.lives(30) if c.status == 7]
        collector.tell(changes)
        collector_rig.wait_rows(switched, changes, 20)
        rig.wait_for(lambda: collector.metrics()["job_info_changes_left_out_total"] > 0, 10)
        assert collector.metrics()["job_info_jobs_owed"] == 10
    rig.wait_for(lambda: collector.metrics()["job_info_jobs_owed"] == 0, 30)
    assert len(jobs(switched)) == 10 and collector.log.read_text().count("no more are remembered") == 1
    collector.kill()


def test_collector_job_info_tries_a_deadlock_again_and_refuses_nothing(image, server, switched, tmp_path):
    """Somebody who writes rows of job_info in the other order, as the fetcher could. It is tried once more, at once."""
    collector = start(image, switched, tmp_path)
    switched.execute("INSERT INTO job_info (job_id, status) VALUES (1, 'x'), (2, 'x')")
    other = switched.connect()
    other.autocommit = False
    cursor = other.cursor()
    cursor.execute("UPDATE job_info SET status = 'y' WHERE job_id = 2")
    since = switched.rows("SELECT now()::timestamp")[0][0]
    changes = life(1, (7, "wn1.example")) + life(2, (7, "wn1.example"))
    collector.tell(changes)
    rig.wait_for(lambda: switched.rows("SELECT count(*) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'")[0][0] == 1, 10, 0.02)
    cursor.execute("UPDATE job_info SET status = 'y' WHERE job_id = 1")  # which the collector has: a deadlock, and it is ours that ends
    other.commit()
    other.close()
    collector_rig.wait_rows(switched, changes, 20)
    rig.wait_for(lambda: moved(switched, 1, since) and moved(switched, 2, since), 30)
    assert "deadlock detected" in (server.root / "log").read_text()
    assert collector.total("changes_refused_total") == 0 and collector.metrics()["job_info_writes_failed_total"] == 0
    collector.kill()


def test_collector_job_info_stays_in_step_when_a_change_is_refused(image, switched, tmp_path):
    collector = start(image, switched, tmp_path)
    switched.execute("ALTER TABLE job_status_changes ADD CONSTRAINT not_this CHECK (job_id <> 7000500)")
    changes = [Change(7_000_000 + i, 7, collector_rig.now_ms() - 1000 + i) for i in range(1000)]
    collector.tell(changes)
    wait_jobs(switched, [c.job for c in changes if c.job != 7_000_500])
    metrics = collector.metrics()
    assert metrics['changes_refused_total{reason="by_database"}'] == 1 and metrics["job_info_writes_failed_total"] == 0
    collector.kill()


def waits_for_a_lock(db) -> bool:
    query = "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'"
    return db.rows(query)[0][0] > 0


def test_collector_job_info_is_owed_by_the_one_that_added_the_change_only(image, switched, tmp_path):
    one, other = (start(image, switched, tmp_path, name) for name in ("one", "other"))
    changes = collector_rig.lives(100)
    with held(switched):
        one.tell(changes)
        collector_rig.wait_rows(switched, changes, 20)
        other.tell(changes)  # all of it is there already
        rig.wait_for(lambda: other.metrics()["rows_repeated_total"] == len(changes), 20)
        assert (one.metrics()["job_info_jobs_owed"], other.metrics()["job_info_jobs_owed"]) == (100, 0)
    wait_jobs(switched, range(7_000_000, 7_000_100), 30)
    for collector in (one, other):
        collector.kill()


def test_collector_job_info_is_not_blamed_for_a_lock_on_the_changes(image, switched, tmp_path):
    collector = start(image, switched, tmp_path)
    lock = switched.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    changes = life(1, *RAN)
    collector.tell(changes)
    rig.wait_for(lambda: collector.metrics()["writes_failed_total"] >= 1, 20)
    assert collector.metrics()["job_info_writes_failed_total"] == 0, collector.log.read_text()
    lock.rollback()
    lock.close()
    collector_rig.wait_rows(switched, changes, 30)
    wait_jobs(switched, {1})
    assert collector.metrics()["job_info_writes_failed_total"] == 0
    collector.kill()


def test_collector_job_info_is_not_blamed_for_a_statement_that_is_cancelled(image, switched, tmp_path):
    """As by statement_timeout. It is thrown on, and the changes are tried again, job_info with them."""
    collector = start(image, switched, tmp_path)
    switched.execute("CREATE FUNCTION cancel() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE query_canceled; END $$")
    switched.execute("CREATE TRIGGER cancel BEFORE INSERT ON job_info FOR EACH ROW EXECUTE FUNCTION cancel()")
    # from STARTED on, each with a row of job_info: one of the earlier ones, written by itself, would be in no one's way
    changes = life(1, *RAN[2:])
    collector.tell(changes)
    rig.wait_for(lambda: collector.metrics()["writes_failed_total"] >= 2, 20)
    assert collector.metrics()["job_info_writes_failed_total"] == 0 and collector_rig.rows(switched) == set()
    switched.execute("DROP TRIGGER cancel ON job_info")
    collector_rig.wait_rows(switched, changes, 30)
    wait_jobs(switched, {1})
    collector.kill()


def test_collector_job_info_is_blamed_for_a_row_of_it_that_stays_held(image, switched, tmp_path):
    collector = start(image, switched, tmp_path)
    switched.execute("INSERT INTO job_info (job_id) VALUES (1)")
    lock = switched.connect()
    lock.autocommit = False
    lock.cursor().execute("UPDATE job_info SET status = 'x' WHERE job_id = 1")
    changes = life(1, *RAN)
    collector.tell(changes)
    collector_rig.wait_rows(switched, changes, 20)
    metrics = collector.metrics()
    assert metrics["job_info_writes_failed_total"] == 1 and metrics["writes_failed_total"] == 0, collector.log.read_text()
    lock.rollback()
    lock.close()
    rig.wait_for(lambda: collector.metrics()["job_info_jobs_owed"] == 0, 30)
    collector.kill()


def test_collector_job_info_does_not_take_a_lost_connection_for_its_own_trouble(image, switched, tmp_path):
    """While what is owed is written. Ten times faster: it is tried every second."""
    collector = collector_rig.Collector(image, switched, tmp_path, env=ON, faster=10)
    collector.wait_up(switched)
    with gone(switched):
        collector.tell(life(1, *RAN))
        rig.wait_for(lambda: collector.metrics()["job_info_jobs_owed"] == 1, 20)
        switched.execute("CREATE FUNCTION slow() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_sleep(3); RETURN NEW; END $$")
        switched.execute("CREATE TRIGGER slow BEFORE INSERT ON job_info_elsewhere FOR EACH ROW EXECUTE FUNCTION slow()")
        failed = collector.metrics()["job_info_writes_failed_total"]
    sleeping = "SELECT pid FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event = 'PgSleep'"
    ((pid,),) = rig.wait_for(lambda: switched.rows(sleeping), 20, 0.05)
    before = collector.metrics()
    switched.execute("SELECT pg_terminate_backend(%s)", (pid,))
    rig.wait_for(lambda: collector.metrics()["writes_failed_total"] > before["writes_failed_total"], 20)
    assert collector.metrics()["job_info_writes_failed_total"] == before["job_info_writes_failed_total"] >= failed
    switched.execute("DROP TRIGGER slow ON job_info")
    wait_jobs(switched, {1}, 30)
    collector.kill()


def test_collector_job_info_that_is_owed_waits_for_a_lock_no_longer_than_a_second(image, switched, tmp_path):
    """It is written between two batches of changes: what it waits, they wait."""
    collector = start(image, switched, tmp_path)
    with gone(switched):
        collector.tell(life(1, *RAN))
        rig.wait_for(lambda: collector.metrics()["job_info_jobs_owed"] == 1, 20)
    lock = switched.connect()
    lock.autocommit = False
    lock.cursor().execute("INSERT INTO job_info (job_id) VALUES (1)")  # the next try, ten seconds later, waits for this
    query = "SELECT extract(epoch FROM clock_timestamp() - query_start) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'"
    seen = []

    def waited_and_gave_up() -> bool:
        waiting = switched.rows(query)
        seen.extend(float(seconds) for (seconds,) in waiting)
        return bool(seen) and not waiting

    rig.wait_for(waited_and_gave_up, 30, 0.05)
    assert max(seen) < 2.5, seen  # the changes' own wait is five seconds
    lock.rollback()
    lock.close()
    wait_jobs(switched, {1}, 30)
    collector.kill()


def test_collector_job_info_that_is_owed_does_not_keep_the_program_from_ending(image, switched, tmp_path):
    collector = start(image, switched, tmp_path)
    with held(switched):
        changes = life(1, *RAN)
        collector.tell(changes)
        collector_rig.wait_rows(switched, changes, 20)
        assert collector.terminate() == 0
    assert "ending with 1 jobs that job_info has not got" in collector.log.read_text()


def test_collector_job_info_goes_by_utc_whatever_the_java_machine_takes_for_its_zone(image, switched, tmp_path):
    collector = start(image, switched, tmp_path, options=["-Duser.timezone=Pacific/Kiritimati"])
    collector.tell(life(1, *RAN))
    wait_jobs(switched, {1})
    ((ahead,),) = switched.rows("SELECT abs(extract(epoch FROM last_update - (now() AT TIME ZONE 'UTC'))) FROM job_info")
    assert ahead < 120
    collector.kill()
