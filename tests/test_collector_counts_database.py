"""job_counts whatever the database does meanwhile, which the changes of status never notice; its views; `make counts`."""

from __future__ import annotations

import contextlib
import csv
import datetime
import io
import os
import subprocess
import time

import collector_rig
import rig
from collector_rig import Change
from counts_rig import (
    COLUMNS,
    Count,
    all_jobs,
    change_within,
    cover,
    has_counts,
    heard,
    refused,
    run,
    start,
    then,
    wait_counts,
)


def test_collector_counts_are_written_after_the_changes_that_wait(image, server, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    server.stop()
    sets = [s for i in range(3) for s in (Count(then(i)), all_jobs(then(i)))]
    collector.send(s.line() for s in sets)
    changes = collector_rig.lives(3000)  # 21,000 changes: more than four batches
    collector.tell(changes)
    rig.wait_for(lambda: collector.metrics()["changes_waiting"] == len(changes), 20)
    time.sleep(6)  # the sets are judged meanwhile, the first of each place after 4 s
    server._serve()
    empty.close()
    wait_counts(empty, sets, 30)
    rig.wait_for(lambda: collector.metrics()["changes_waiting"] == 0, 30)
    assert empty.rows("SELECT (SELECT min(written_at) FROM job_counts) > (SELECT max(written_at) FROM job_status_changes)") == [(True,)]
    collector.kill()


def test_collector_counts_wait_while_the_database_is_away(image, server, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    server.stop()
    sets = [s for i in range(3) for s in (Count(then(i)), all_jobs(then(i)))]
    collector.send(s.line() for s in sets)
    time.sleep(4)  # two rounds
    change = Change(7_000_001, 15, collector_rig.now_ms())
    collector.tell([change])
    server._serve()
    empty.close()
    wait_counts(empty, sets)
    rig.wait_for(lambda: change.row() in collector_rig.rows(empty), 10)
    assert collector.process.poll() is None
    collector.kill()


def test_collector_counts_that_the_table_refuses_are_counted_and_the_changes_go_on(image, server, empty, tmp_path):
    with contextlib.closing(server.connect(empty.name, "postgres")) as admin:
        admin.cursor().execute("CREATE TABLE job_counts (at timestamptz, site text)")  # somebody else's, which we may not write
        collector = heard(run(image, empty, tmp_path), empty)
        sets = [Count(then()), all_jobs(then())]
        collector.send(s.line() for s in cover() + sets)
        rig.wait_for(lambda: collector.metrics()["counts_writes_failed_total"] >= 2, 15)
        for turn in range(5):
            change_within(collector, empty, 7_000_000 + turn, 3)
            time.sleep(0.5)
        metrics = collector.metrics()
        assert metrics["writes_failed_total"] == 0 and metrics["counts_rows_written_total"] == 0
        log = collector.log.read_text()
        assert log.count("takes no counts") == 1 and "written again after the break" not in log
        admin.cursor().execute("DROP TABLE job_counts")
    wait_counts(empty, sets)  # it makes its own
    rig.wait_for(lambda: "takes counts again" in collector.log.read_text(), 10)
    collector.kill()


def test_collector_counts_make_a_table_anew_that_someone_has_dropped(image, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    before = Count(then())
    collector.send([before.line()])
    wait_counts(empty, [before])
    empty.execute("DROP TABLE job_counts CASCADE")
    after = Count(then(1))
    collector.send([after.line()])
    wait_counts(empty, [after])
    assert empty.rows("SELECT count(*) FROM job_counts_daily")[0][0] == 1, "the views, too"
    collector.kill()


def test_collector_counts_table_that_somebody_holds_does_not_hold_up_the_changes(image, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    lock = empty.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_counts IN EXCLUSIVE MODE")
    one = Count(then())
    collector.send([one.line()])
    rig.wait_for(lambda: collector.metrics()["counts_writes_failed_total"] >= 1, 15)
    for turn in range(10):
        change_within(collector, empty, 7_000_000 + turn, 4)
        time.sleep(0.3)
    assert collector.metrics()["writes_failed_total"] == 0
    lock.rollback()
    lock.close()
    wait_counts(empty, [one])
    collector.kill()


def test_collector_counts_writes_the_others_when_a_row_is_refused_and_keeps_all_when_every_one_is(image, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    empty.execute("ALTER TABLE job_counts ADD CONSTRAINT not_this CHECK (site <> 'Made_Up_3')")
    sets = [Count(then(), f"Made_Up_{n}") for n in range(20)]
    collector.send(s.line() for s in sets)
    others = [s for s in sets if s.node != "Made_Up_3"]
    wait_counts(empty, others)
    rig.wait_for(lambda: refused(collector, "by_database") == 1, 10)
    assert "Made_Up_3" in collector.log.read_text()
    empty.execute("ALTER TABLE job_counts ADD CONSTRAINT none CHECK (false) NOT VALID")  # the table's fault, not the rows'
    more = [Count(then(1), f"Made_Up_{n}") for n in range(20) if n != 3]
    collector.send(s.line() for s in more)
    rig.wait_for(lambda: collector.metrics()["counts_writes_failed_total"] >= 2, 15)
    assert refused(collector, "by_database") == 1, "nothing is given up"
    change_within(collector, empty, 7_000_000, 4)
    empty.execute("ALTER TABLE job_counts DROP CONSTRAINT none")
    wait_counts(empty, others + more)
    collector.kill()


def test_collector_counts_leave_the_connection_of_the_changes_as_it_was_or_broken_for_them_to_notice(image, empty):
    # An asynchronous replica that takes over may not have had what was committed last, and only a broken connection that the
    # writer of the changes sees for itself makes it write that again. The counts must not mend one behind its back.
    url = f"jdbc:postgresql://127.0.0.1:{empty.server.port}/{empty.name}"
    process = image.java("CollectorConnection", url, stdout=subprocess.PIPE, text=True)
    said, _ = process.communicate(timeout=60)
    assert said.strip().splitlines()[-3:] == ["left as found: true", "its own statement fails: true", "the changes notice: true"], said
    assert process.returncode == 0


def made(image, empty, tmp_path):
    """The table and its views, made by the program, which is then gone."""
    collector = start(image, empty, tmp_path, covered=False)
    collector.kill()


def test_collector_counts_views_by_the_hour_and_the_day_show_a_gap_as_a_gap(image, empty, tmp_path):
    made(image, empty, tmp_path)
    noon = datetime.datetime(2026, 12, 1, 12, tzinfo=datetime.UTC)
    minute = datetime.timedelta(minutes=1)

    def row(at, running, waiting, started, done, killed, site="Made_Up"):
        empty.execute(
            "INSERT INTO job_counts (at, site, running_jobs, waiting_jobs, started_jobs, entered_done, entered_killed) VALUES (%s, %s, %s, %s, %s, %s, %s)",
            (at, site, running, waiting, started, done, killed),
        )

    row(noon, 10, 1, 4, 5, None)
    row(noon + 2 * minute, 20, 2, 6, 7, None)
    row(noon + 4 * minute, 61, None, 8, 9, None)
    row(noon + 190 * minute, 40, 4, 1, 1, 0)  # three hours later, and nothing between
    row(noon + 12 * 60 * minute - minute, 1, 1, 1, 1, 1)  # 23:59
    row(noon + 12 * 60 * minute + minute, 2, 2, 2, 2, 2)  # 00:01 of the next day
    row(noon, 1000, 100, 50, 500, 50, "Other")
    empty.execute("SET timezone = 'Asia/Kathmandu'")  # 5 h 45 min ahead: the views go by UTC
    select = (
        "SELECT at, running_jobs_min, running_jobs_mean, running_jobs_max, waiting_jobs_mean, started_jobs_mean, entered_done, entered_done_max, entered_killed, sets, sets_expected "
        "FROM {} WHERE site = 'Made_Up' ORDER BY at"
    )

    def of(view):
        found = empty.rows(select.format(view))
        return [(h[0] - noon) / minute for h in found], [tuple(None if v is None else float(v) for v in h[1:]) for h in found]

    assert of("job_counts_hourly") == (
        [0, 180, 660, 720],
        [
            (10, 30.3, 61, 1.5, 6, 21, 9, None, 3, 30),  # what never came stays unknown: never 0
            (40, 40, 40, 4, 1, 1, 1, 0, 1, 30),
            (1, 1, 1, 1, 1, 1, 1, 1, 1, 30),
            (2, 2, 2, 2, 2, 2, 2, 2, 1, 30),
        ],
    )
    assert of("job_counts_daily") == ([-720, 720], [(1, 26.4, 61, 2, 4, 23, 9, 1, 5, 720), (2, 2, 2, 2, 2, 2, 2, 2, 1, 720)])
    for view in ("job_counts_hourly", "job_counts_daily"):
        peaks = empty.rows(f"SELECT entered_started_max, entered_done_max, entered_any_error_max FROM {view} WHERE site = 'Other'")
        assert peaks == [(None, 500, None)], view
    assert empty.rows("SELECT site, entered_done FROM job_counts_daily WHERE site = 'Other'") == [("Other", 500)]


def test_collector_counts_view_by_set_compares_sites_of_one_set_that_are_a_millisecond_apart(image, empty, tmp_path):
    made(image, empty, tmp_path)
    noon = datetime.datetime(2026, 12, 1, 12, tzinfo=datetime.UTC)
    for after, site in ((0, "Made_Up"), (1, "Other-One"), (120_000, "Made_Up"), (120_001, "Other-One")):
        empty.execute("INSERT INTO job_counts (at, site, running_jobs) VALUES (%s, %s, 1)", (noon + datetime.timedelta(milliseconds=after), site))
    found = empty.rows("SELECT site, set_at, at FROM job_counts_by_set WHERE at >= %s ORDER BY at", (noon,))
    later = noon + datetime.timedelta(seconds=120)
    assert [(site, set_at) for site, set_at, _ in found] == [("Made_Up", noon), ("Other-One", noon), ("Made_Up", later), ("Other-One", later)]


def kubectl_that_asks(directory, db):
    """A stand-in for kubectl whose pod of the database is this test's server: the SQL of `make counts` really runs."""
    directory.mkdir()
    program = directory / "kubectl"
    program.write_text(
        "#!/bin/bash\n"
        'case "$*" in\n'
        "  'config current-context') echo ours ;;\n"
        "  'config view '*) echo https://cluster.example:6443 ;;\n"
        "  *' exec --stdin '*)\n"
        '    while [ "$1" != -- ]; do shift; done; shift\n'
        f'    PATH="{db.server.bin}:$PATH" PGHOST=127.0.0.1 PGPORT={db.server.port} PGUSER=mon_user PGDATABASE={db.name} exec "$@" ;;\n'
        '  *) echo "the stand-in does not know: $*" >&2; exit 1 ;;\n'
        "esac\n"
    )
    program.chmod(0o755)

    def make(*arguments):
        # nothing of our own environment that could name a cluster; PostgreSQL's programs may need the libraries' path
        env = {name: os.environ[name] for name in ("LD_LIBRARY_PATH",) if name in os.environ}
        env |= {"PATH": f"{directory}:{os.environ['PATH']}", "HOME": str(directory), "TMPDIR": str(directory)}
        command = ["make", "--no-print-directory", "counts", "NAMESPACE=jobs", "CONTEXT=ours", "DB_POD=db", *arguments]
        return subprocess.run(command, cwd=rig.REPO, env=env, capture_output=True, text=True, timeout=60)

    return make


def table(result) -> list[list[str]]:
    assert result.returncode == 0, result.stderr
    return list(csv.reader(io.StringIO(result.stdout)))


def test_collector_counts_make_counts_gives_them_as_csv(image, empty, tmp_path):
    made(image, empty, tmp_path)
    make = kubectl_that_asks(tmp_path / "bin", empty)
    insert = "INSERT INTO job_counts (at, site, running_jobs, entered_done) VALUES (%s, %s, %s, %s)"
    empty.execute(insert, ("2026-12-01 12:00:00.123+00", "(all jobs)", 100, 30))
    empty.execute(insert, ("2026-12-01 12:00:00+00", "Made_Up", 10, 3))
    empty.execute(insert, ("2026-12-01 12:02:00+00", "Made_Up", 20, None))
    empty.execute(insert, ("2026-12-02 12:00:00+00", 'it\'s, "quoted"', 1, 1))
    header = ["at", "site", *COLUMNS, "written_at"]

    def said(line: list[str], head: list[str] = header) -> dict:
        return {name: value for name, value in zip(head, line, strict=True) if value and name != "written_at"}

    result = make("SINCE=2026-12-01", "UNTIL=2026-12-03")
    found = table(result)
    assert found[0] == header and [said(line) for line in found[1:]] == [{"at": "2026-12-01 12:00:00.123+00", "site": "(all jobs)", "running_jobs": "100", "entered_done": "30"}]
    assert "Cluster https://cluster.example:6443" in result.stderr

    every = table(make("SINCE=2026-12-01 12:01", "UNTIL=2026-12-03", "SITE=*"))
    assert [line[:2] for line in every[1:]] == [["2026-12-01 12:02:00+00", "Made_Up"], ["2026-12-02 12:00:00+00", 'it\'s, "quoted"']]
    one = table(make("SINCE=2026-12-01", "UNTIL=2026-12-01 12:01", "SITE=Made_Up"))
    assert [said(line) for line in one[1:]] == [{"at": "2026-12-01 12:00:00+00", "site": "Made_Up", "running_jobs": "10", "entered_done": "3"}]
    assert table(make("SINCE=2026-12-01", 'SITE=it\'s, "quoted"'))[1][1] == 'it\'s, "quoted"'

    hourly = table(make("SINCE=2026-12-01", "UNTIL=2026-12-03", "RESOLUTION=1h", "SITE=Made_Up"))
    assert hourly[0][:5] == ["at", "site", "running_jobs_min", "running_jobs_mean", "running_jobs_max"] and hourly[0][-2:] == ["sets", "sets_expected"]
    wanted = {
        "at": "2026-12-01 12:00:00+00",
        "site": "Made_Up",
        "running_jobs_min": "10",
        "running_jobs_mean": "15.0",
        "running_jobs_max": "20",
        "entered_done": "3",
        "entered_done_max": "3",
    }
    assert [said(line, hourly[0]) for line in hourly[1:]] == [wanted | {"sets": "2", "sets_expected": "30"}]
    daily = table(make("SINCE=2026-12-01", "RESOLUTION=1d", "SITE=Made_Up"))
    assert [said(line, daily[0]) for line in daily[1:]] == [wanted | {"at": "2026-12-01 00:00:00+00", "sets": "2", "sets_expected": "720"}]
    # without SINCE only what is young, and nothing is no error
    assert table(make()) == [header]

    for wrong in ("SINCE=not a time", "RESOLUTION=1m"):
        assert make(wrong).returncode == 2
    assert table(make("SINCE=2026-12-01", "SITE=x'; DROP TABLE job_counts; --")) == [header] and has_counts(empty)
