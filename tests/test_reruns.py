"""A job that has run again gets its trace again: anybody may start any job again under the same number. It shows by its
reports, which the collector writes into last_update."""

from __future__ import annotations

import dataclasses
import time

import pytest
import rig
import world

FASTER = 60  # 5 minutes of silence are 5 s here; the look for those that have reported again comes every 10 s
FAST = 300  # that is every 2 s, the look for rows from before every 6 s, and five tries, 72 minutes, take 15 s

JOB = world.FIRST_ID + 1_000_000  # none of world.make's
OUT_OF_DATE = (rig.REPO / "scripts/sql/traces-out-of-date.sql").read_text()


def record(landing, *jobs, ago="20 min"):
    landing.execute("INSERT INTO job_info (job_id, site, last_update) SELECT unnest(%s), 'Made-Up', now() - %s::interval", (list(jobs), ago))


def report(landing, job):
    """As the collector does when it hears of a job."""
    landing.execute("UPDATE job_info SET last_update = now() WHERE job_id = %s", (job,))


def runs_again(stub, landing, job: world.Job):
    stub.tell("job " + job.line())
    time.sleep(0.3)  # the stub reads it in a thread of its own
    report(landing, job.id)


def trace(landing, job) -> dict:
    """The row, or nothing."""
    with landing.conn.cursor() as cur:
        cur.execute("SELECT * FROM trace WHERE job_id = %s", (job,))
        names = [column[0] for column in cur.description]
        return dict(zip(names, cur.fetchone() or ()))


def noted(landing, job) -> tuple:
    """(trace_set, whether the trace is as CERN had it after the last report, status)"""
    ((flag, current, status),) = landing.rows("SELECT trace_set, trace_read_at > last_update, status FROM job_info WHERE job_id = %s", (job,))
    return flag, current, status


def read_at(landing, job):
    return landing.rows("SELECT trace_read_at FROM job_info WHERE job_id = %s", (job,))[0][0]


def asked(stub, kind, job) -> int:
    return sum(job in r.jobs for r in stub.requests() if r.kind == kind)


def read_again(fetcher) -> list[float]:
    """[replaced, the same, gone]; and the rows replaced are counted by themselves, too."""
    m = fetcher.metrics()
    counts = [m[f'job_details_traces_read_again_total{{result="{result}"}}'] for result in ("replaced", "the_same", "gone")]
    assert m["job_details_traces_replaced_total"] == counts[0]
    return counts


def fetching(image, key, stub, landing, tmp_path, faster=FASTER, name="fetcher") -> rig.Fetcher:
    return rig.Fetcher(image, key, stub.port, landing, tmp_path, name, 120, 8, faster)


def test_a_job_that_has_run_again_gets_the_trace_of_its_last_run(image, key, landing, tmp_path):
    """Twice over. The last time with a run of which hardly anything is known: what the earlier ones used must not stay."""
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example", site="ALICE::First::ARC", wall=1800, cpu=5000, rss=4000, ttl=86400)
    second = world.Run(end=now - 3600, host="second.example", site="ALICE::Second::ARC", wall=600, cpu=1000, rss=2000)
    third = world.Run(end=now - 1800, seen=False, ttl=None)
    like_second, like_third = JOB + 1, JOB + 2  # jobs that have run like that only, and are read once
    old_words = world.ran(like_second, second)  # about its master job: both spellings are read
    # many empty lines: reading the text must not take much longer for them (a pattern that runs across lines would, for minutes)
    old_words = dataclasses.replace(old_words, trace=old_words.trace.replace("Masterjob is", "Master Job is") + "\n" * 300_000)
    stub = rig.Stub(image, key, [world.ran(JOB, first), old_words, world.ran(like_third, third)], tmp_path)
    record(landing, JOB, like_second, like_third)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: all(trace(landing, job) for job in (JOB, like_second, like_third)), 60)
    assert [trace(landing, JOB)[c] for c in ("host", "walltime", "maxrss", "requestedttl")] == ["first.example", 1800, 4000 << 20, 86400]
    assert trace(landing, JOB)["masterjobid"] == world.FIRST_ID - 5
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "ERROR_E"), 10)

    def all_but_its_number(job) -> dict:
        row = trace(landing, job)
        return {name: value for name, value in row.items() if name not in ("job_id", "pid")}

    runs_again(stub, landing, world.ran(JOB, first, second))
    rig.wait_for(lambda: trace(landing, JOB)["host"] == "second.example", 60)
    assert all_but_its_number(JOB) == all_but_its_number(like_second)
    assert [trace(landing, JOB)[c] for c in ("walltime", "maxrss", "cputime", "site", "requestedttl")] == [600, 2000 << 20, 1000, "ALICE::Second::ARC", 72000]
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "DONE"), 10)

    runs_again(stub, landing, world.ran(JOB, first, second, third))
    rig.wait_for(lambda: trace(landing, JOB)["host"] is None, 60)
    assert all_but_its_number(JOB) == all_but_its_number(like_third)
    assert [trace(landing, JOB)[c] for c in ("walltime", "maxrss", "site", "cpuefficiency", "requestedttl")] == [-1, -1, None, None, -1]
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "DONE"), 10)

    time.sleep(3 * 600 / FASTER)
    assert asked(stub, "GetTraceLog", JOB) == 3 and asked(stub, "GetJDL", JOB) == 1, "the JDL of a job is one for all its runs"
    assert read_again(fetcher) == [2, 0, 0]
    assert landing.rows(OUT_OF_DATE) == []
    fetcher.kill()


def test_the_site_is_the_name_of_the_element_that_the_trace_names_and_no_guess(image, key, landing, tmp_path):
    """In rows as MLClient makes them, with the site of the job's first report. A trace that names an element gives the name
    of its site, and none where site_names has none; one that names no element leaves the row's site."""
    now = int(time.time())
    known, unnamed, silent = JOB, JOB + 1, JOB + 2
    runs = {known: world.Run(end=now - 3600, site="ALICE::FZK::HTC"), unnamed: world.Run(end=now - 3600, site="ALICE::Nowhere::ARC")}
    runs[silent] = world.Run(end=now - 3600, seen=False)
    stub = rig.Stub(image, key, [world.ran(job, run) for job, run in runs.items()], tmp_path)
    record(landing, *runs)  # with the site 'Made-Up'
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: all(trace(landing, job) for job in runs), 60)
    assert [trace(landing, job)["site"] for job in runs] == ["ALICE::FZK::HTC", "ALICE::Nowhere::ARC", None]
    assert dict(landing.rows("SELECT job_id, site FROM job_info")) == {known: "FZK_HTC", unnamed: None, silent: "Made-Up"}
    fetcher.kill()


def test_a_job_that_only_reported_late_costs_one_more_question(image, key, landing, tmp_path):
    stub = rig.Stub(image, key, [world.ran(JOB, world.Run(end=int(time.time()) - 3600))], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: trace(landing, JOB), 60)
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "DONE"), 10)
    version = "SELECT xmin::text FROM trace"
    row, asked_at = landing.rows(version), read_at(landing, JOB)

    report(landing, JOB)
    rig.wait_for(lambda: read_again(fetcher)[1] == 1, 60)
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "DONE"), 10)
    assert landing.rows(version) == row and read_at(landing, JOB) > asked_at, "the row in trace is not even written"
    job_info = "SELECT xmin::text FROM job_info"
    written = landing.rows(job_info)
    time.sleep(3 * 600 / FASTER)
    assert landing.rows(job_info) == written, "nor anything else, again and again"
    assert asked(stub, "GetTraceLog", JOB) == 2
    assert read_again(fetcher) == [0, 1, 0]
    fetcher.kill()


def test_when_cern_has_no_trace_of_the_later_run_the_old_row_stays_as_old_as_it_was(image, key, landing, tmp_path):
    """Five tries, as for any answer without what was asked for: CERN's server also gives an empty text when it cannot
    fetch the log. Then the job is given up, and trace_read_at still says that the row may be out of date."""
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example")
    others = world.make(150, time.time() - 3600, 1, (10, 20), troubles={})
    stub = rig.Stub(image, key, [world.ran(JOB, first), *others], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path, FAST)
    rig.wait_for(lambda: trace(landing, JOB), 60)
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "ERROR_E"), 10)
    old, asked_at = trace(landing, JOB), read_at(landing, JOB)

    runs_again(stub, landing, dataclasses.replace(world.ran(JOB, first, world.Run(end=now - 3600)), trace=""))
    waiting = iter(others)

    def given_up():
        record(landing, next(waiting).id)  # tries count only while others get answers
        return read_again(fetcher)[2] == 1

    rig.wait_for(given_up, 70, 0.5)
    questions = asked(stub, "GetTraceLog", JOB)
    time.sleep(5)  # 25 minutes
    assert asked(stub, "GetTraceLog", JOB) == questions, "no more"
    assert 1 + 5 <= questions <= 1 + 12, "the first, five tries, and those that did not count, as nobody else had got an answer since"
    assert trace(landing, JOB) == old and read_at(landing, JOB) == asked_at
    assert noted(landing, JOB) == (True, False, "DONE")
    assert read_again(fetcher) == [0, 0, 1]
    assert fetcher.metrics()['job_details_jobs_given_up{kind="trace"}'] == 1
    assert landing.rows(OUT_OF_DATE) == [(JOB,)]
    fetcher.kill()


def test_a_new_row_that_the_database_refuses_leaves_the_old_one(image, key, landing, tmp_path):
    """As gone: the old row stays, trace_read_at too, and nobody asks over and over."""
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example")
    stub = rig.Stub(image, key, [world.ran(JOB, first)], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: trace(landing, JOB), 60)
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "ERROR_E"), 10)
    old, asked_at = trace(landing, JOB), read_at(landing, JOB)

    landing.execute("ALTER TABLE trace ADD CONSTRAINT refused CHECK (host <> 'second.example')")
    runs_again(stub, landing, world.ran(JOB, first, world.Run(end=now - 3600, host="second.example")))
    rig.wait_for(lambda: read_again(fetcher)[2] == 1, 60)
    time.sleep(3 * 600 / FASTER)
    assert trace(landing, JOB) == old and read_at(landing, JOB) == asked_at
    assert asked(stub, "GetTraceLog", JOB) == 2
    assert read_again(fetcher) == [0, 0, 1]
    fetcher.kill()


def before_the_note(landing, job, silent_for, ended_before_the_last_report, noted=False, status="DONE"):
    """A row as written before trace_read_at was there, or with the note."""
    landing.execute(
        "INSERT INTO job_info (job_id, site, last_update, jdl_set, trace_set, status, trace_read_at) "
        "VALUES (%s, 'Made-Up', now() - %s::interval, true, true, %s, CASE WHEN %s THEN now() END)",
        (job, silent_for, status, noted),
    )
    landing.execute(
        "INSERT INTO trace (job_id, host, finalTimestamp, lastStatusChangeTimestamp) SELECT job_id, 'first.example', ms, ms FROM "
        "(SELECT job_id, (extract(epoch FROM last_update::timestamptz - %s::interval) * 1000)::bigint ms FROM job_info WHERE job_id = %s) j",
        (ended_before_the_last_report, job),
    )


def test_rows_from_before_the_note_are_read_once_the_longest_silent_first(image, key, landing, tmp_path):
    """Where a job has reported long after its trace ended, it may have run again since: CERN keeps the trace for five days. Not
    in the order of their numbers, and behind the work of the day."""
    now = int(time.time())
    four_days, two_days, an_hour = JOB + 2, JOB + 3, JOB + 1
    before_the_note(landing, four_days, "4 days", "1 hour")
    before_the_note(landing, two_days, "2 days", "31 min")
    before_the_note(landing, an_hour, "1 hour", "2 hours")
    ended_just_before, too_old, has_its_note = JOB + 4, JOB + 5, JOB + 6
    before_the_note(landing, ended_just_before, "1 hour", "29 min")
    before_the_note(landing, too_old, "6 days", "1 day")
    before_the_note(landing, has_its_note, "1 hour", "2 hours", noted=True)
    of_the_day = JOB + 7
    record(landing, of_the_day)

    later = {four_days: now - 4 * 86400, two_days: now - 2 * 86400, an_hour: now - 4 * 3600}  # the last one is what we have already
    jobs = [world.ran(job, world.Run(end=end, host="last.example")) for job, end in later.items()]
    others = [world.ran(job, world.Run(end=now - 3600)) for job in (ended_just_before, too_old, has_its_note, of_the_day)]
    stub = rig.Stub(image, key, jobs + others, tmp_path)
    (tmp_path / "fetcher-state").mkdir()
    (tmp_path / "fetcher-state/stop").touch()  # until every look has been, and everything stands in line
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 1, FAST)
    # the three, and the job of the day, which has been silent as long
    rig.wait_for(lambda: fetcher.metrics().get('job_details_jobs_waiting{kind="status",backlog="true"}') == 4, 60)
    time.sleep(1)
    (fetcher.state / "stop").unlink()
    rig.wait_for(lambda: read_again(fetcher)[:2] == [2, 1] and trace(landing, of_the_day), 60)

    old = [r.jobs[0] for r in stub.requests() if r.kind == "GetTraceLog" and r.jobs[0] != of_the_day]
    assert old == [four_days, two_days, an_hour]
    in_order = [(r.kind, r.jobs[0]) for r in stub.requests() if r.kind in ("GetJDL", "GetTraceLog")]
    assert in_order.index(("GetJDL", of_the_day)) < in_order.index(("GetTraceLog", two_days)), "at most the first was taken before the others stood in line"
    assert {job: trace(landing, job)["host"] for job in later} == {four_days: "last.example", two_days: "last.example", an_hour: "first.example"}
    rig.wait_for(lambda: all(noted(landing, job) == (True, True, "DONE") for job in later), 10)

    time.sleep(2 * 1800 / FAST)
    assert [r.jobs[0] for r in stub.requests() if r.kind == "GetTraceLog" and r.jobs[0] != of_the_day] == old
    untouched = "SELECT count(*) FROM trace JOIN job_info USING (job_id) WHERE job_id = ANY(%s) AND host = 'first.example' AND (trace_read_at IS NULL) = %s"
    assert landing.rows(untouched, ([ended_just_before, too_old], True)) == [(2,)]
    assert landing.rows(untouched, ([has_its_note], False)) == [(1,)]
    assert landing.rows(OUT_OF_DATE) == [(too_old,)], "what can no longer be had is still listed"
    fetcher.kill()


@pytest.mark.parametrize("running_ask", [None, 3600], ids=["beside MLClient", "without MLClient"])
def test_a_job_that_runs_again_is_asked_for_no_trace_until_cern_says_that_it_has_ended(image, key, landing, tmp_path, running_ask):
    """Its change to RUNNING moves last_update, and the new collector hears nothing more while it runs: silent, it looks like one
    whose report came late. With the note of when its trace was read, or without, as in the rows from before: CERN is asked
    for its status first, and for the trace only when it says that the job has ended."""
    now = int(time.time())
    noted_one, from_before = JOB, JOB + 1
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example")
    going = world.Run(end=now + 3600, wall=3700, host="second.example", ends=False)  # CERN says RUNNING
    stub = rig.Stub(image, key, [world.ran(noted_one, first), world.ran(from_before, first, going)], tmp_path)
    record(landing, noted_one)
    before_the_note(landing, from_before, "20 min", "2 hours", status="ERROR_E")
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 8, FAST, running_ask=running_ask)
    rig.wait_for(lambda: trace(landing, noted_one), 60)
    rig.wait_for(lambda: noted(landing, noted_one) == (True, True, "ERROR_E"), 10)
    runs_again(stub, landing, world.ran(noted_one, first, going))
    old = {job: trace(landing, job) for job in (noted_one, from_before)}
    read_so_far = asked(stub, "GetTraceLog", noted_one)

    time.sleep(4 * 1800 / FAST)  # both looks, again and again, and long enough for five tries
    assert [asked(stub, "GetTraceLog", job) for job in (noted_one, from_before)] == [read_so_far, 0]
    assert all(asked(stub, "GetPS", job) >= 1 for job in (noted_one, from_before))
    assert fetcher.metrics()['job_details_jobs_given_up{kind="trace"}'] == 0 and read_again(fetcher) == [0, 0, 0]
    assert {job: trace(landing, job) for job in old} == old

    for job in old:
        report(landing, job)  # before the server says that it has ended: told later, its report would be a late one
        stub.tell("job " + world.ran(job, first, world.Run(end=now - 60, host="second.example")).line())
    rig.wait_for(lambda: all(trace(landing, job)["host"] == "second.example" for job in old), 60)
    rig.wait_for(lambda: all(noted(landing, job) == (True, True, "DONE") for job in old), 10)
    replaced, _, gone = read_again(fetcher)  # how often the same: a look can take a row whose answer is under way
    assert (replaced, gone) == (2, 0) and fetcher.metrics()['job_details_jobs_given_up{kind="trace"}'] == 0
    fetcher.kill()


def test_a_row_from_before_the_note_that_cern_no_longer_lists_still_has_its_trace_read(image, key, landing, tmp_path):
    """The status comes first; where CERN has none any more, the trace says itself whether the job has ended."""
    now = int(time.time())
    before_the_note(landing, JOB, "2 days", "1 hour")
    gone = dataclasses.replace(world.ran(JOB, world.Run(end=now - 2 * 86400, host="last.example")), trouble="unknown")
    stub = rig.Stub(image, key, [gone], tmp_path)
    fetcher = fetching(image, key, stub, landing, tmp_path, FAST)
    rig.wait_for(lambda: trace(landing, JOB)["host"] == "last.example", 60)
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "DONE"), 10)
    kinds = [r.kind for r in stub.requests() if JOB in r.jobs]
    assert kinds[0] == "GetPS" and kinds[-1] == "GetTraceLog", kinds
    fetcher.kill()


def test_an_answer_about_the_status_replaces_no_newer_one(image, key, landing, tmp_path):
    """CERN says DONE. One row already has the answer to a question that was sent after ours."""
    ahead, behind = JOB, JOB + 1
    for job, since in ((ahead, "1 hour"), (behind, "-1 hour")):
        landing.execute(
            "INSERT INTO job_info (job_id, site, status, status_read_at, last_update) VALUES (%s, 'Made-Up', 'ERROR_E', now() + %s::interval, now() - interval '20 min')",
            (job, since),
        )
    before = dict(landing.rows("SELECT job_id, status_read_at FROM job_info"))
    run = world.Run(end=int(time.time()) - 3600)
    stub = rig.Stub(image, key, [world.ran(ahead, run), world.ran(behind, run)], tmp_path)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: trace(landing, ahead) and trace(landing, behind), 60)
    fetcher.kill()
    found = {job: (status, since) for job, status, since in landing.rows("SELECT job_id, status, status_read_at FROM job_info")}
    assert found[ahead] == ("ERROR_E", before[ahead])
    assert found[behind][0] == "DONE" and found[behind][1] > before[behind]


def test_killed_between_the_two_questions(image, key, landing, tmp_path):
    """The status of the later run is written, the trace is still the earlier one's: the next fetcher asks."""
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example")
    stub = rig.Stub(image, key, [world.ran(JOB, first)], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: trace(landing, JOB), 60)
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "ERROR_E"), 10)

    stub.tell("holdtraces yes")
    runs_again(stub, landing, world.ran(JOB, first, world.Run(end=now - 3600, host="second.example")))
    rig.wait_for(lambda: asked(stub, "GetTraceLog", JOB) == 2, 60)
    fetcher.kill()
    assert noted(landing, JOB) == (True, False, "DONE") and trace(landing, JOB)["host"] == "first.example"
    stub.tell("holdtraces no")
    fetcher = fetching(image, key, stub, landing, tmp_path, name="next")
    rig.wait_for(lambda: trace(landing, JOB)["host"] == "second.example", 60)
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "DONE"), 10)
    fetcher.kill()


def test_a_trace_read_again_while_a_run_goes_on_waits_for_its_end(image, key, landing, tmp_path):
    """Put back by its agent, a job runs again without the line that says so: until it ends, the row would be a mixture of the
    two runs. A first reading keeps such a row, as it is better than none."""
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example")
    going = world.Run(end=now - 3600, host="second.example", resubmitted=False, ends=False)
    other = JOB + 1  # read for the first time while its second run goes on
    stub = rig.Stub(image, key, [world.ran(JOB, first), world.ran(other, first, going)], tmp_path)
    record(landing, JOB, other)
    fetcher = fetching(image, key, stub, landing, tmp_path, FAST)
    rig.wait_for(lambda: trace(landing, JOB) and trace(landing, other), 60)
    assert [trace(landing, other)[c] for c in ("host", "finaltimestamp")] == ["second.example", first.end * 1000]
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "ERROR_E"), 10)
    old, asked_at = trace(landing, JOB), read_at(landing, JOB)

    runs_again(stub, landing, world.ran(JOB, first, going))  # CERN says DONE already, and its log is behind
    rig.wait_for(lambda: asked(stub, "GetTraceLog", JOB) >= 3, 60)
    assert trace(landing, JOB) == old and read_at(landing, JOB) == asked_at
    stub.tell("job " + world.ran(JOB, first, dataclasses.replace(going, ends=True)).line())
    rig.wait_for(lambda: trace(landing, JOB)["finaltimestamp"] == going.end * 1000, 60)
    assert trace(landing, JOB)["host"] == "second.example"
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "DONE"), 10)
    fetcher.kill()


def test_a_failed_job_that_is_found_done_has_its_trace_read_again_without_a_report(image, key, landing, tmp_path):
    """The check of failed jobs finds it: it has run again. Also the next fetcher knows, as the database says so."""
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example")
    stub = rig.Stub(image, key, [world.ran(JOB, first)], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path, FAST)
    rig.wait_for(lambda: trace(landing, JOB), 60)
    rig.wait_for(lambda: noted(landing, JOB) == (True, True, "ERROR_E"), 10)
    fetcher.kill()

    stub.tell("job " + world.ran(JOB, first, world.Run(end=now - 3600, host="second.example")).line())  # no report
    stub.tell("holdtraces yes")
    fetcher = fetching(image, key, stub, landing, tmp_path, FAST, name="finds")
    rig.wait_for(lambda: asked(stub, "GetTraceLog", JOB) == 2, 60)
    fetcher.kill()
    assert noted(landing, JOB) == (True, True, "DONE") and trace(landing, JOB)["host"] == "first.example"
    assert landing.rows(OUT_OF_DATE) == [(JOB,)]
    stub.tell("holdtraces no")
    fetcher = fetching(image, key, stub, landing, tmp_path, FAST, name="next")
    rig.wait_for(lambda: trace(landing, JOB)["host"] == "second.example", 60)
    time.sleep(5)  # the looks, again and again
    assert asked(stub, "GetTraceLog", JOB) == 3
    assert landing.rows(OUT_OF_DATE) == []
    fetcher.kill()


def test_a_failed_job_that_has_reported_since_is_asked_about_by_one_look_only(image, key, landing, tmp_path):
    """The check of failed jobs would ask about it, too: two questions at once, whose answers could overtake each other."""
    now = int(time.time())
    landing.execute(
        "INSERT INTO job_info (job_id, site, last_update, jdl_set, trace_set, status, trace_read_at) "
        "VALUES (%s, 'Made-Up', now() - interval '2 hours', true, true, 'ERROR_E', now() - interval '3 hours')",
        (JOB,),
    )
    landing.execute("INSERT INTO trace (job_id, host, finalTimestamp, lastStatusChangeTimestamp) VALUES (%s, 'first.example', 1, 1)", (JOB,))
    stub = rig.Stub(image, key, [world.ran(JOB, world.Run(end=now - 3600, state="ERROR_E", host="second.example"))], tmp_path)
    (tmp_path / "fetcher-state").mkdir()
    (tmp_path / "fetcher-state/stop").touch()  # until every look has been
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 8, 10)
    rig.wait_for(lambda: fetcher.metrics().get('job_details_jobs_waiting{kind="status",backlog="true"}') == 1, 60)
    time.sleep(2)
    (fetcher.state / "stop").unlink()
    rig.wait_for(lambda: trace(landing, JOB)["host"] == "second.example", 60)
    time.sleep(2)
    fetcher.kill()
    assert sum(r.jobs.count(JOB) for r in stub.requests() if r.kind == "GetPS") == 1
