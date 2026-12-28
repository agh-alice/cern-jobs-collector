"""What CERN's queue says of a job besides its status, and the fetcher keeps: resubmissions, error code, priority and price.
Written with the status, in the same statement. One of them alone is a reason to write the row of a job that has ended, and of
no other: the price of a job that runs may move."""

from __future__ import annotations

import dataclasses
import time

import rig
import world

FASTER = 60
FAST = 300  # the hourly check of a failed job comes after 12 s, then 24 s after that

JOB = world.FIRST_ID + 3_000_000  # none of world.make's
NAN = float("nan")


def job(number: int, queued: tuple, **run) -> world.Job:
    return dataclasses.replace(world.ran(number, world.Run(**{"end": int(time.time()) - 3600, **run})), queued=queued)


def record(landing, *jobs):
    landing.execute("INSERT INTO job_info (job_id, site, last_update) SELECT unnest(%s), 'Made-Up', now() - interval '20 min'", ([j.id for j in jobs],))


def kept(landing) -> dict[int, tuple]:
    """{job: (status, resubmissions, error_code, priority, price)}"""
    return {r[0]: r[1:] for r in landing.rows("SELECT job_id, status, resubmissions, error_code, priority, price FROM job_info")}


def versions(landing) -> dict[int, str]:
    return dict(landing.rows("SELECT job_id, xmin::text FROM job_info"))


def asked(stub, number: int) -> int:
    return sum(number in r.jobs for r in stub.requests() if r.kind == "GetPS")


def test_what_the_queue_says_comes_with_the_status(image, key, landing, tmp_path):
    """-1 is what the library says where CERN has no error code: then NULL. Everything else is kept as it comes, 0 too: the
    library says 0 also where CERN has nothing. And each set is counted."""
    nothing = job(JOB, (0, -1, 0, 0.0))
    everything = job(JOB + 1, (2, 134, -7, 0.30000000000000004), state="ERROR_E")
    agents_own_code = job(JOB + 2, (1, -104, 0, 0.0), state="ERROR_V")
    jobs = [nothing, everything, agents_own_code]
    stub = rig.Stub(image, key, jobs, tmp_path)
    record(landing, *jobs)
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 8, FASTER)
    rig.wait_for(lambda: landing.rows("SELECT count(*) FROM job_info WHERE trace_set AND status_read_at IS NOT NULL") == [(3,)], 60)
    assert kept(landing) == {
        nothing.id: ("DONE", 0, None, 0, 0.0),
        everything.id: ("ERROR_E", 2, 134, -7, 0.3),
        agents_own_code.id: ("ERROR_V", 1, -104, 0, 0.0),
    }
    m = fetcher.metrics()
    counted = {name: m[f'job_details_status_values_total{{column="{name}"}}'] for name in ("resubmissions", "error_code", "priority", "price")}
    assert counted == {"resubmissions": 2, "error_code": 2, "priority": 1, "price": 1} and m['job_details_status_jobs_total{listed="true"}'] == 3
    fetcher.kill()


def test_an_answer_to_an_earlier_question_replaces_none_of_them(image, key, landing, tmp_path):
    ahead = job(JOB, (2, 134, 7, 2.0), state="ERROR_E")
    behind = job(JOB + 1, (2, 134, 7, 2.0), state="ERROR_E")
    stub = rig.Stub(image, key, [ahead, behind], tmp_path)
    record(landing, ahead, behind)
    landing.execute("UPDATE job_info SET status_read_at = now() + interval '1 hour', resubmissions = 3 WHERE job_id = %s", (ahead.id,))
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 8, FASTER)
    rig.wait_for(lambda: landing.rows("SELECT count(*) FROM job_info WHERE trace_set") == [(2,)], 60)
    fetcher.kill()
    assert kept(landing) == {ahead.id: (None, 3, None, None, None), behind.id: ("ERROR_E", 2, 134, 7, 2.0)}


def test_one_of_them_alone_writes_the_row_of_a_job_that_has_ended_once(image, key, landing, tmp_path):
    """The hourly check of failed jobs: an answer that says the same writes nothing, whatever the price is, also one that is no
    number; one that says something else of any of the four writes the row."""
    odd = job(JOB, (1, 134, 0, NAN), state="ERROR_E")
    awkward = job(JOB + 1, (1, 134, 0, 0.30000000000000004), state="ERROR_E")
    stub = rig.Stub(image, key, [odd, awkward], tmp_path)
    record(landing, odd, awkward)
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 8, FAST)
    rig.wait_for(lambda: landing.rows("SELECT count(*) FROM job_info WHERE trace_set AND status_read_at IS NOT NULL") == [(2,)], 60)
    rig.wait_for(lambda: landing.rows("SELECT count(*) FROM job_info WHERE trace_read_at IS NOT NULL") == [(2,)], 10)
    first = versions(landing)
    rig.wait_for(lambda: asked(stub, odd.id) >= 2 and asked(stub, awkward.id) >= 2, 60)
    time.sleep(1)
    assert versions(landing) == first, "confirmed, and not written again"

    stub.tell("job " + dataclasses.replace(awkward, queued=(2, 134, 0, 0.30000000000000004)).line())
    rig.wait_for(lambda: kept(landing)[awkward.id][1] == 2, 60)
    changed = versions(landing)
    assert changed[awkward.id] != first[awkward.id] and changed[odd.id] == first[odd.id]
    fetcher.kill()


def test_of_a_job_that_runs_one_of_them_alone_is_no_reason_to_write_its_row(image, key, landing, tmp_path):
    """Beside MLClient, where a status that is confirmed is not written: else every running job would be written each hour for
    a price that moves. When it has ended, it is."""
    end = int(time.time()) + 3600
    running = job(JOB, (0, -1, 0, 1.0), end=end, wall=3700, ends=False)
    stub = rig.Stub(image, key, [running], tmp_path)
    record(landing, running)
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 8, FAST)
    # its JDL is asked for, too, and the note of that is a write of the row: only after it
    rig.wait_for(lambda: kept(landing)[running.id][0] == "RUNNING" and landing.rows("SELECT jdl_set FROM job_info") == [(True,)], 60)
    first = versions(landing)
    stub.tell("job " + dataclasses.replace(running, queued=(0, -1, 5, 2.0)).line())
    time.sleep(0.3)  # the stub reads it in a thread of its own
    before = asked(stub, running.id)
    rig.wait_for(lambda: asked(stub, running.id) >= before + 2, 60)
    assert versions(landing) == first and kept(landing)[running.id] == ("RUNNING", 0, None, 0, 1.0)

    stub.tell("job " + job(JOB, (0, -1, 5, 2.0)).line())
    rig.wait_for(lambda: kept(landing)[running.id] == ("DONE", 0, None, 5, 2.0), 60)
    fetcher.kill()


def test_of_a_job_that_is_seen_to_run_they_are_written_with_the_time_it_was_seen(image, key, landing, tmp_path):
    """Without MLClient every answer about a running job is written, so they come along."""
    running = job(JOB, (0, -1, 0, 1.0), end=int(time.time()) + 3600, wall=3700, ends=False)
    stub = rig.Stub(image, key, [running], tmp_path)
    record(landing, running)
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 8, FAST, running_ask=3600)
    rig.wait_for(lambda: kept(landing)[running.id][0] == "RUNNING", 60)
    stub.tell("job " + dataclasses.replace(running, queued=(0, -1, 5, 2.0)).line())
    rig.wait_for(lambda: kept(landing)[running.id] == ("RUNNING", 0, None, 5, 2.0), 60)
    fetcher.kill()
