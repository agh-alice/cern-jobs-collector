"""The course of a job's CPU, memory and disk, in trace_usage: written with every row of trace, with empty lists where the
trace has no line of it, never deleted, and never at the cost of the row of trace. Which lines of a trace count, and how their
seconds are told, is tested in tests/java/Units.java."""

from __future__ import annotations

import dataclasses
import subprocess
import time
from decimal import Decimal

import pytest
import rig
import world
from test_reruns import FASTER, JOB, asked, noted, read_again, record, report, runs_again, trace
from test_rows import check_metrics

LISTS = ("run_seconds", "core_seconds", "cpu_percent", "cpu_seconds", "memory_percent", "rss_mb", "virtual_mb", "disk_mb", "rss_max_mb", "virtual_max_mb", "disk_max_mb")
EMPTY = {name: [] for name in LISTS}


def line(at: int, core_seconds: int, disk=15) -> str:
    """What the job's agent writes; every number says which of the columns it belongs to."""
    cpu_percent, memory, cpu_seconds, rss, virtual = 95.5, 1.25, core_seconds / 2, 1000 + core_seconds / 4, 2000 + core_seconds / 4
    return f"{at} [proc      ]: 00:00:01 {core_seconds} {cpu_percent} {memory} {cpu_seconds} {rss} {virtual} 8 6 2000 1.00 5000.00 9000.00 {disk} 99"


def expected(*run_seconds: int, cores=1, disk=15) -> dict:
    core_seconds = [cores * s for s in run_seconds]
    return {
        "run_seconds": list(run_seconds),
        "core_seconds": core_seconds,
        "cpu_percent": [95.5] * len(run_seconds),
        "cpu_seconds": [s / 2 for s in core_seconds],
        "memory_percent": [1.25] * len(run_seconds),
        "rss_mb": [1000 + s / 4 for s in core_seconds],
        "virtual_mb": [2000 + s / 4 for s in core_seconds],
        "disk_mb": [disk] * len(run_seconds),
        "rss_max_mb": [5000.0] * len(run_seconds),
        "virtual_max_mb": [9000.0] * len(run_seconds),
        "disk_max_mb": [99] * len(run_seconds),
    }


def with_lines(job: world.Job, *lines: str) -> world.Job:
    """The job with these lines of the course, and none of its own."""
    rest = [x for x in job.trace.splitlines() if "[proc" not in x]
    return dataclasses.replace(job, trace="\n".join([*rest, *lines]) + "\n")


def started(run: world.Run) -> int:
    """When world.trace_of says that this run changed to STARTED."""
    return run.end - run.wall - 58


def lines_of(run: world.Run, *seconds: int, cores=1) -> list[str]:
    """A line of the course so many seconds after the run has started."""
    return [line(started(run) + s, cores * s) for s in seconds]


def ran(job_id: int, *seconds: int, cores=1, run: world.Run | None = None) -> world.Job:
    """A job that ran once, an hour ago."""
    run = run or world.Run(end=int(time.time()) - 3600, wall=3000)
    return with_lines(world.ran(job_id, run), *lines_of(run, *seconds, cores=cores))


def courses(landing) -> dict[int, dict]:
    with landing.conn.cursor() as cur:
        cur.execute("SELECT * FROM trace_usage")
        names = [column[0] for column in cur.description]
        assert names == ["job_id", *LISTS]
        return {row[0]: dict(zip(names[1:], row[1:])) for row in cur.fetchall()}


def version(landing, job) -> str:
    """Changes with every write of the job's row."""
    return landing.rows("SELECT xmin::text FROM trace_usage WHERE job_id = %s", (job,))[0][0]


def fetching(image, key, stub, landing, tmp_path, name="fetcher", **options) -> rig.Fetcher:
    return rig.Fetcher(image, key, stub.port, landing, tmp_path, name, 120, 8, FASTER, **options)


def counts(fetcher) -> list[float]:
    """[rows, lines, traces without lines, traces whose course was refused]"""
    m = fetcher.metrics()
    return [m[f"job_details_usage_{what}_total"] for what in ("rows", "lines", "without_lines", "refused")]


def test_the_course_of_a_job_is_written_with_its_row_of_trace(image, key, landing, tmp_path):
    some, none, garbage, eight = JOB, JOB + 1, JOB + 2, JOB + 3
    run = world.Run(end=int(time.time()) - 3600, wall=3000)
    start = started(run)
    # in the order in which they arrived; and whatever a user's program has put into the trace
    good = (line(start + 1210, 1210), line(start + 10, 10), line(start + 610, 610))
    hostile = (
        line(start + 700, 700)[:-9],  # cut off
        line(start + 710, 710) + " 1",
        line(start + 720, 720).replace(" 95.5 ", " nan "),
        line(start + 730, 730).replace(" 95.5 ", " -1.00 "),
        line(start + 740, 740).replace(" 95.5 ", f" {'9' * 60} "),
        line(start + 750, 750).replace(" 15 99", f" {'9' * 20} 99"),
        f"{start + 760} [proc      ]: Execution completed. Time spent: real 1.0, user 2.0, sys 3.0, ",
        f"{start + 770} [trace     ]: '; DROP TABLE trace; -- {{1,2}} NULL",
    )
    jobs = [
        with_lines(ran(some, run=run), *good, *hostile),
        ran(none, run=run),
        with_lines(ran(garbage, run=run), *hostile),
        ran(eight, 10, 610, 1210, cores=8, run=run),  # its core seconds go eight times as fast as the clock
    ]
    stub = rig.Stub(image, key, jobs, tmp_path)
    record(landing, some, none, garbage, eight)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: all(trace(landing, job) for job in (some, none, garbage, eight)), 60)
    rig.wait_for(lambda: counts(fetcher) == [4, 6, 2, 0], 20)
    assert courses(landing) == {some: expected(10, 610, 1210), none: EMPTY, garbage: EMPTY, eight: expected(10, 610, 1210, cores=8)}
    assert courses(landing)[eight]["core_seconds"] == [80, 4880, 9680]
    share = (rig.REPO / "scripts/sql/usage.sql").read_text()  # what `make verify` asks
    assert landing.rows(share) == [(4, Decimal("100.0"), Decimal("50.0"))]
    check_metrics(fetcher.page("metrics"))
    fetcher.kill()


def test_a_course_is_replaced_when_the_row_of_trace_is_and_left_when_that_is_left(image, key, landing, tmp_path):
    again, late = JOB, JOB + 1
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", wall=1000)
    second = world.Run(end=now - 3600, wall=1000)
    third = world.Run(end=now - 1800, wall=1000)

    def job(*runs, seconds):
        earlier = [x for x in world.ran(again, *runs).trace.splitlines() if "[proc" in x][:-1]
        return with_lines(world.ran(again, *runs), *earlier, *lines_of(runs[-1], *seconds))

    stub = rig.Stub(image, key, [job(first, seconds=(10, 610)), ran(late, 10, 620)], tmp_path)
    record(landing, again, late)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: len(courses(landing)) == 2, 60)
    assert courses(landing) == {again: expected(10, 610), late: expected(10, 620)}
    rig.wait_for(lambda: noted(landing, again) == (True, True, "ERROR_E") and noted(landing, late) == (True, True, "DONE"), 10)

    # a job that only reported late: its trace is the same, and nothing is written again
    unchanged = version(landing, late)
    report(landing, late)
    rig.wait_for(lambda: read_again(fetcher)[1] == 1, 60)
    assert version(landing, late) == unchanged and courses(landing)[late] == expected(10, 620)

    # run again: the lines of the earlier run are in the text, and do not count
    runs_again(stub, landing, job(first, second, seconds=(20, 320, 620)))
    rig.wait_for(lambda: read_again(fetcher)[0] == 1, 60)
    assert courses(landing)[again] == expected(20, 320, 620)
    rig.wait_for(lambda: noted(landing, again) == (True, True, "DONE"), 10)

    # and once more, with a last run of which the trace says nothing: the course of the second must not stay, and the row
    # does, so that whoever loads the table further sees it change
    written = version(landing, again)
    runs_again(stub, landing, job(first, second, third, seconds=()))
    rig.wait_for(lambda: read_again(fetcher)[0] == 2, 60)
    assert trace(landing, again)["finaltimestamp"] == third.end * 1000
    assert courses(landing) == {again: EMPTY, late: expected(10, 620)} and version(landing, again) != written
    fetcher.kill()


BROKEN = {
    "missing": ("DROP TABLE trace_usage", None),
    "not allowed": ("REVOKE INSERT, UPDATE, DELETE ON trace_usage FROM mon_user", "GRANT INSERT, UPDATE, DELETE ON trace_usage TO mon_user"),
    "a trigger": (
        "CREATE FUNCTION no() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE ''no''; END'; CREATE TRIGGER no BEFORE INSERT ON trace_usage FOR EACH ROW EXECUTE FUNCTION no()",
        "DROP TRIGGER no ON trace_usage",
    ),
}


@pytest.mark.parametrize("trouble", BROKEN)
def test_a_table_that_cannot_be_written_costs_no_row_of_trace(image, key, landing, tmp_path, trouble):
    """And is tried again: once it can be written, the courses come again, without a restart."""
    harm, mend = BROKEN[trouble]
    landing.execute(harm)
    first, later = [JOB, JOB + 1, JOB + 2], JOB + 3
    stub = rig.Stub(image, key, [ran(job, 10, 610) for job in [*first, later]], tmp_path)
    record(landing, *first)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: all(trace(landing, job) for job in first), 60)
    assert all(noted(landing, job)[0] for job in first)
    rig.wait_for(lambda: counts(fetcher) == [0, 0, 0, 3], 20)
    assert "trace_usage cannot be written" in fetcher.log.read_text()

    if mend:
        assert courses(landing) == {}
        landing.execute(mend)
    else:
        rig.psql(landing, rig.TABLES)
    time.sleep(2 * 60 / FASTER)
    record(landing, later)
    rig.wait_for(lambda: trace(landing, later), 60)
    rig.wait_for(lambda: courses(landing) == {later: expected(10, 610)}, 20)
    fetcher.kill()


def test_a_course_that_the_database_refuses_leaves_the_row_of_trace(image, key, landing, tmp_path):
    """Its own row of trace is written, with its flag, and empty lists in place of the course, which also replace what an
    earlier run has left; the courses of the others are written. A row of trace that is refused takes no course with it, and
    leaves the old one."""
    refused, fine, again, kept = JOB, JOB + 1, JOB + 2, JOB + 3
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example", wall=1000)

    def job(job_id, *runs, seconds):
        return with_lines(world.ran(job_id, *runs), *lines_of(runs[-1], *seconds))

    landing.execute("ALTER TABLE trace_usage ADD CONSTRAINT refused CHECK (core_seconds[1] <> 7)")  # an empty list passes
    landing.execute("ALTER TABLE trace ADD CONSTRAINT refused CHECK (host <> 'second.example')")
    stub = rig.Stub(image, key, [ran(refused, 7), ran(fine, 10), job(again, first, seconds=(10,)), job(kept, first, seconds=(10,))], tmp_path)
    record(landing, refused, fine, again, kept)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: all(trace(landing, j) for j in (refused, fine, again, kept)), 60)
    rig.wait_for(lambda: all(noted(landing, j)[0] for j in (refused, fine, again, kept)), 10)
    assert courses(landing) == {refused: EMPTY, **{j: expected(10) for j in (fine, again, kept)}}
    rig.wait_for(lambda: counts(fetcher)[3] == 1, 20)
    rig.wait_for(lambda: noted(landing, again) == (True, True, "ERROR_E") and noted(landing, kept) == (True, True, "ERROR_E"), 10)

    runs_again(stub, landing, job(again, first, world.Run(end=now - 3600, host="third.example", wall=1000), seconds=(7,)))
    runs_again(stub, landing, job(kept, first, world.Run(end=now - 3600, host="second.example", wall=1000), seconds=(20,)))
    rig.wait_for(lambda: read_again(fetcher) == [1, 0, 1], 60)
    assert trace(landing, again)["host"] == "third.example" and courses(landing)[again] == EMPTY
    assert trace(landing, kept)["host"] == "first.example" and courses(landing)[kept] == expected(10)
    assert counts(fetcher)[3] == 2
    assert asked(stub, "GetTraceLog", kept) == 2
    fetcher.kill()


#: by what every row of trace_usage can be refused: each for itself, so that no statement says it is the table
EVERY_ROW_REFUSED = {
    "a new column that has to be filled": ["ALTER TABLE trace_usage ADD COLUMN one_more int NOT NULL"],
    "a constraint for some, a trigger for the others": [
        "ALTER TABLE trace_usage ADD CONSTRAINT refused CHECK (cardinality(run_seconds) = 0)",
        "CREATE FUNCTION no() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN IF cardinality(NEW.run_seconds) = 0 THEN RAISE ''no''; END IF; RETURN NEW; END'",
        "CREATE TRIGGER no BEFORE INSERT ON trace_usage FOR EACH ROW EXECUTE FUNCTION no()",
    ],
}


@pytest.mark.parametrize("trouble", EVERY_ROW_REFUSED)
def test_a_table_that_refuses_every_row_is_left_alone_and_each_trace_is_counted_once(image, server, landing, tmp_path, trouble):
    """A batch of 40 is not taken apart to its last trace, but until one has shown that it is the table. Of the next batch
    nothing is refused any more. Every trace written without its row is counted, once, with lines and without; one that is
    written no more is not."""
    for harm in EVERY_ROW_REFUSED[trouble]:
        landing.execute(harm)
    record(landing, *range(JOB, JOB + 80))
    process = image.java("OneBatch", server.port, landing.name, tmp_path / "parser", JOB, 40, stdout=subprocess.PIPE, text=True)
    said = process.communicate(timeout=120)[0]
    assert process.returncode == 0, said
    after = [x[x.index(" written ") + 1 :] for x in said.splitlines() if " written " in x and " refused " in x]
    assert after == ["written 40 refused 40", "written 40 refused 80", "written 0 refused 80"], said
    assert landing.rows("SELECT count(*), (SELECT count(*) FROM trace_usage), (SELECT count(*) FROM job_info WHERE trace_set) FROM trace") == [(80, 0, 80)]
    errors = [x for x in (server.root / "log").read_text().splitlines() if "ERROR:" in x]
    assert 1 <= len(errors) <= 8, errors


def test_a_trace_of_which_a_run_goes_on_is_not_read_for_its_course(image, key, landing, tmp_path):
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", wall=1000)
    going = world.Run(end=now - 3600, resubmitted=False, ends=False, seen=False)  # assigned again, and not watched yet
    stub = rig.Stub(image, key, [with_lines(world.ran(JOB, first), *lines_of(first, 10))], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: trace(landing, JOB), 60)
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "ERROR_E") and counts(fetcher) == [1, 1, 0, 0], 20)
    runs_again(stub, landing, world.ran(JOB, first, going))
    rig.wait_for(lambda: asked(stub, "GetTraceLog", JOB) >= 3, 60)
    assert counts(fetcher) == [1, 1, 0, 0] and courses(landing) == {JOB: expected(10)}
    fetcher.kill()


def test_switched_off_it_does_not_touch_the_table(image, key, landing, tmp_path):
    landing.execute("DROP TABLE trace_usage")  # any statement that named it would fail
    stub = rig.Stub(image, key, [ran(JOB, 10, 610)], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path, keep_usage="false")
    rig.wait_for(lambda: trace(landing, JOB), 60)
    assert counts(fetcher) == [0, 0, 0, 0]
    assert "trace_usage" not in fetcher.log.read_text()
    fetcher.kill()


def test_a_switch_that_is_neither_true_nor_false_stops_it(image, key, landing, tmp_path):
    stub = rig.Stub(image, key, [ran(JOB, 10)], tmp_path)
    fetcher = fetching(image, key, stub, landing, tmp_path, keep_usage="off")
    assert fetcher.process.wait(20) != 0
    assert "KEEP_USAGE is not true or false" in fetcher.log.read_text() and not stub.requests()
