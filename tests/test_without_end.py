"""CERN can kill a whole master job at once, and the traces of its jobs simply stop: no final state. Such a trace is taken as it
is at the fifth try, the last, where the job has ended by its status (docs/operations/job-details-fetcher.md)."""

from __future__ import annotations

import dataclasses
import time

import rig
import world
from test_reruns import FAST, JOB, asked, fetching, noted, read_again, record, runs_again, trace

#: how whoever reads the table tells a row made of a trace without an end
TOLD = "SELECT job_id FROM trace WHERE savingTimestamp <= 0 OR lastStatusChangeTimestamp < finalTimestamp ORDER BY job_id"
TIMES = ("finaltimestamp", "savingtimestamp", "laststatuschangetimestamp")


def while_others_end(landing, others, what, seconds: float = 90):
    """A try counts only where another job's trace has been written since the one before: so a job ends every half second."""
    others = iter(others)

    def done():
        record(landing, next(others).id)
        return what()

    rig.wait_for(done, seconds, 0.5)


def made_up(n: int) -> list[world.Job]:
    return world.make(n, time.time() - 3600, 1, (10, 20), troubles={})


def times(landing, job) -> tuple:
    row = trace(landing, job)
    return tuple(row[c] for c in TIMES)


def without(job: world.Job, lines: int) -> world.Job:
    return dataclasses.replace(job, trace="".join(job.trace.splitlines(keepends=True)[:-lines]))


def kept(landing, job: int, status: str, read: str) -> None:
    """A row of job_info whose job last reported 20 minutes ago, with a status that was read so long ago."""
    landing.execute(
        "INSERT INTO job_info (job_id, site, status, status_read_at, last_update) VALUES (%s, 'Made-Up', %s, now() - %s::interval, now() - interval '20 min')",
        (job, status, read),
    )


def test_the_trace_of_a_killed_job_is_taken_as_it_is_at_the_last_try(image, key, landing, tmp_path):
    now = int(time.time())
    end = now - 3600
    running, saving, late, goes_on = JOB, JOB + 1, JOB + 2, JOB + 3
    delisted, read_before, seen_running = JOB + 4, JOB + 5, JOB + 6  # CERN does not list these any more
    says_killed = JOB + 7  # its trace says so at the end, which the parser does not count as an end
    stops = world.Run(end=end, state="KILLED", ends=False)
    ends = world.Run(end=end, state="ERROR_E")
    killed = world.Run(end=end, state="KILLED")
    gone = dataclasses.replace(world.ran(delisted, stops), trouble="unknown")
    jobs = [
        world.ran(running, stops),
        without(world.ran(saving, killed), 1),  # its last line is the one that says it is saving
        world.ran(late, stops),
        world.ran(goes_on, world.Run(end=now + 3600, ends=False)),
        gone,
        dataclasses.replace(gone, id=read_before),
        dataclasses.replace(gone, id=seen_running),
        world.ran(says_killed, killed),
    ]
    others = made_up(200)
    stub = rig.Stub(image, key, [*jobs, *others], tmp_path)
    record(landing, running, saving, late, goes_on, says_killed)
    kept(landing, delisted, "KILLED", "10 min")
    kept(landing, read_before, "KILLED", "30 min")  # before its last report: nothing is known of it since
    kept(landing, seen_running, "RUNNING", "10 min")
    fetcher = fetching(image, key, stub, landing, tmp_path, FAST)
    feed = iter(others)

    # an end that comes between two tries is taken
    while_others_end(landing, feed, lambda: asked(stub, "GetTraceLog", late) >= 3)
    assert not trace(landing, late) and not trace(landing, running), "not before the last try"
    stub.tell("job " + world.ran(late, ends).line())

    def settled():
        return all(trace(landing, job) for job in (running, saving, late, delisted, says_killed)) and fetcher.metrics()['job_details_jobs_given_up{kind="trace"}'] == 2

    while_others_end(landing, feed, settled)
    started = end - stops.wall - 60
    # host and site as the parser gives them; the end is the last line's, the line with the use 30 s before the run ended
    row = trace(landing, running)
    assert (row["host"], row["site"], row["startedtimestamp"]) == (stops.host, stops.site, (started + 2) * 1000)
    assert times(landing, running) == times(landing, delisted) == ((end - 30) * 1000, -1, (started + 3) * 1000)
    assert times(landing, saving) == ((end - 20) * 1000 + 1, (end - 20) * 1000, (end - 20) * 1000)
    assert times(landing, says_killed) == (end * 1000 + 1, (end - 20) * 1000, end * 1000)
    assert times(landing, late) == (end * 1000, (end - 20) * 1000, end * 1000)
    assert not trace(landing, goes_on) and asked(stub, "GetTraceLog", goes_on) == 0, "it runs"
    assert not trace(landing, read_before) and not trace(landing, seen_running)
    assert [job for (job,) in landing.rows(TOLD)] == [running, saving, delisted, says_killed], "and no other row of these fits"
    assert fetcher.metrics()["job_details_traces_without_an_end_total"] == 4
    for job in (running, saving, delisted, says_killed):
        assert noted(landing, job)[:2] == (True, True)

    # and that is that: a failed job's status is asked for now and then, its trace not again
    questions = {job: asked(stub, "GetTraceLog", job) for job in (running, saving, late, delisted, says_killed)}
    # the late end is told once the third question is there: it can be in the answer to that one already
    assert questions[running] >= 5 and questions[late] in (3, 4, 5)
    time.sleep(5)  # 25 minutes
    assert {job: asked(stub, "GetTraceLog", job) for job in questions} == questions
    fetcher.kill()


def test_a_job_killed_in_a_later_run_gets_the_row_of_that_run_and_a_real_end_replaces_it(image, key, landing, tmp_path):
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example")
    second = world.Run(end=now - 3600, state="KILLED", host="second.example", ends=False)
    others = made_up(200)
    stub = rig.Stub(image, key, [world.ran(JOB, first), *others], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path, FAST)
    feed = iter(others)
    while_others_end(landing, feed, lambda: trace(landing, JOB))
    assert times(landing, JOB)[0] == first.end * 1000

    runs_again(stub, landing, world.ran(JOB, first, second))
    while_others_end(landing, feed, lambda: trace(landing, JOB)["host"] == "second.example")
    started = second.end - second.wall - 60
    assert times(landing, JOB) == ((second.end - 30) * 1000, -1, (started + 3) * 1000)
    assert noted(landing, JOB) == (True, True, "KILLED") and read_again(fetcher) == [1, 0, 0]
    questions = asked(stub, "GetTraceLog", JOB)
    time.sleep(5)
    assert asked(stub, "GetTraceLog", JOB) == questions, "it is not read again for its times"

    # CERN writes the end after all, and the job reports
    ended = dataclasses.replace(second, ends=True, state="ERROR_E")
    runs_again(stub, landing, world.ran(JOB, first, ended))
    while_others_end(landing, feed, lambda: trace(landing, JOB)["finaltimestamp"] == second.end * 1000)
    assert times(landing, JOB) == (second.end * 1000, (second.end - 20) * 1000, second.end * 1000)
    assert landing.rows(TOLD) == []
    fetcher.kill()
