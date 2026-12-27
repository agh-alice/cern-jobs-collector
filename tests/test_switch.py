"""Without MLClient: the new collector writes job_info, and the fetcher takes its work from that (docs/decisions/0010). Both
programs against a real PostgreSQL that MLClient has never been at, and the stand-in for JAliEn.

The collector is fed the changes as MonALISA would send them; the server says of each job what CERN would."""

from __future__ import annotations

import time

import collector_rig
import rig
import world
from collector_rig import Change

# Five minutes of silence are 2.5 s here, and the hour for which a job seen running is left alone 30 s. No faster: the
# fetcher's wait for an answer shrinks with it, to half a second here.
FASTER = 120
HOUR = 3600 / FASTER
ON = {"JOB_INFO": "on", "SILENCE_SECONDS": "86400"}

JOB = world.FIRST_ID + 2_000_000  # none of world.make's
DONE, FAILED, LONG, SHORT, UNHEARD, NEVER = (JOB + i for i in range(6))


def tell(collector, job: int, *steps: tuple[int, str]) -> None:
    """Changes of one job that happen now: (status, node)."""
    now = collector_rig.now_ms()
    collector.tell([Change(job, status, now + i, node) for i, (status, node) in enumerate(steps)])


STARTED = ((5, "NO_SITE"), (6, "wn1.example"), (7, "wn1.example"), (10, "wn1.example"))
ENDED = ((11, "wn1.example"), (15, "wn1.example"))


def row(db, job: int) -> tuple | None:
    """(jdl_set, trace_set, status, site); None without a row."""
    found = db.rows("SELECT jdl_set, trace_set, status, site FROM job_info WHERE job_id = %s", (job,))
    return found[0] if found else None


def traced(db, job: int) -> dict:
    with db.conn.cursor() as cur:
        cur.execute("SELECT * FROM trace WHERE job_id = %s", (job,))
        names = [column[0] for column in cur.description]
        return dict(zip(names, cur.fetchone() or ()))


def asked(stub, job: int, kind: str = "GetPS") -> list[float]:
    return [r.at for r in stub.requests() if job in r.jobs and r.kind == kind]


def fetching(image, key, stub, db, tmp_path, name="fetcher", options=()) -> rig.Fetcher:
    """As the chart starts it where MLClient is off."""
    return rig.Fetcher(image, key, stub.port, db, tmp_path, name, 120, 8, FASTER, options, running_ask=3600)


def both(image, key, stub, db, tmp_path, zones=(None, None)) -> tuple[collector_rig.Collector, rig.Fetcher]:
    """`zones`: what the Java machine of each takes for its own."""
    collectors, fetchers = ([f"-Duser.timezone={zone}"] if zone else [] for zone in zones)
    collector = collector_rig.Collector(image, db, tmp_path, env=ON, faster=FASTER, options=collectors)
    collector.wait_up(db)
    return collector, fetching(image, key, stub, db, tmp_path, options=fetchers)


def test_jobs_from_their_first_change_to_their_trace_without_mlclient(image, key, switched, tmp_path):
    now = int(time.time())
    # A trace names a computing element. Its site has the name that site_names gives it, which no rule would: a run on one
    # that is not there leaves no site rather than a guess.
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example", site="ALICE::UiB::SLURM")
    second = world.Run(end=now - 60, host="second.example", site="ALICE::Nowhere::ARC")
    done = world.ran(DONE, world.Run(end=now - 60, site="ALICE::CERN::CERN-MIRAGE"))
    short = world.ran(SHORT, world.Run(end=now - 10, wall=20, site="ALICE::FZK::HTC"))
    stub = rig.Stub(image, key, [done, world.ran(FAILED, first), short], tmp_path)
    collector, fetcher = both(image, key, stub, switched, tmp_path)

    # From the first change to the trace. A job that only waits has no row, and nobody is asked about it.
    tell(collector, NEVER, (5, "NO_SITE"), (-14, "NO_SITE"))
    tell(collector, DONE, *STARTED, *ENDED)
    tell(collector, SHORT, (7, "wn1.example"), (10, "wn1.example"), (15, "wn1.example"))
    tell(collector, FAILED, *STARTED, (-3, "wn1.example"))
    for job, status, site in ((DONE, "DONE", "CERN-MIRAGE"), (SHORT, "DONE", "FZK_HTC"), (FAILED, "ERROR_E", "UiB_LHC")):
        rig.wait_for(lambda: row(switched, job) == (True, True, status, site), 30)
    assert traced(switched, DONE)["site"] == "ALICE::CERN::CERN-MIRAGE"

    # It is started again, and ends well on an element that has no name.
    stub.tell("job " + world.ran(FAILED, first, second).line())
    time.sleep(0.3)  # the stub reads it in a thread of its own
    tell(collector, FAILED, *STARTED, *ENDED)
    rig.wait_for(lambda: row(switched, FAILED) == (True, True, "DONE", None), 30)
    assert traced(switched, FAILED)["host"] == "second.example"

    assert row(switched, NEVER) is None and not asked(stub, NEVER, "GetJDL") and not asked(stub, NEVER)
    assert collector.metrics()["job_info_writes_failed_total"] == 0
    collector.kill()
    fetcher.kill()


def test_a_job_that_runs_for_hours_is_asked_about_hourly_and_at_once_when_its_end_is_told(image, key, switched, tmp_path):
    begin = time.time()
    end = begin + 2.5 * HOUR
    stub = rig.Stub(image, key, [world.ran(LONG, world.Run(end=int(end), wall=600))], tmp_path)
    # as MLClient left it at the switch, with a site: nothing in the row says whose it is
    switched.execute("INSERT INTO job_info (job_id, last_update, site) VALUES (%s, now() AT TIME ZONE 'UTC', 'CERN')", (LONG,))
    collector, fetcher = both(image, key, stub, switched, tmp_path)
    tell(collector, LONG, *STARTED)
    rig.wait_for(lambda: row(switched, LONG) and row(switched, LONG)[2] == "RUNNING", 30)

    time.sleep(max(0, end + 1 - time.time()))
    before = asked(stub, LONG)
    # once as soon as it has been silent for five minutes, then once an hour: without the hour it would be eight times
    assert 2 <= len(before) <= 4, [round(at - begin, 1) for at in before]
    assert all(later - sooner > 0.8 * HOUR for sooner, later in zip(before, before[1:])), [round(at - begin, 1) for at in before]

    told = time.time()
    tell(collector, LONG, *ENDED)
    rig.wait_for(lambda: row(switched, LONG)[1:3] == (True, "DONE"), HOUR)
    after = asked(stub, LONG)[len(before) :]
    # five minutes of silence, and the looks: long before the hour of the last answer is over
    assert after[0] - told < 0.5 * HOUR and time.time() - told < 0.6 * HOUR, (after[0] - told, time.time() - told)
    collector.kill()
    fetcher.kill()


def test_a_job_whose_end_is_never_told_is_found_by_asking(image, key, switched, tmp_path):
    end = time.time() + 1.5 * HOUR  # the server knows of the end; the stream says nothing
    stub = rig.Stub(image, key, [world.ran(UNHEARD, world.Run(end=int(end), wall=600))], tmp_path)
    collector, fetcher = both(image, key, stub, switched, tmp_path)
    tell(collector, UNHEARD, *STARTED)
    rig.wait_for(lambda: row(switched, UNHEARD) and row(switched, UNHEARD)[2] == "RUNNING", 30)
    rig.wait_for(lambda: row(switched, UNHEARD)[1:3] == (True, "DONE"), 3 * HOUR)
    assert time.time() - end < 1.5 * HOUR, "with the next hourly question"
    collector.kill()
    fetcher.kill()


def test_a_fetcher_that_starts_anew_does_not_ask_about_all_that_run(image, key, switched, tmp_path):
    """What has been seen to run within the hour is in the database, not in the program."""
    jobs = [JOB + 100 + i for i in range(50)]
    running = world.Run(end=int(time.time()) + 3600, wall=7200)  # by the server's clock it began an hour ago
    stub = rig.Stub(image, key, [world.ran(job, running) for job in jobs], tmp_path)
    collector, fetcher = both(image, key, stub, switched, tmp_path)
    for job in jobs:
        tell(collector, job, *STARTED)
    rig.wait_for(lambda: switched.rows("SELECT count(*) FROM job_info WHERE status = 'RUNNING' AND jdl_set")[0][0] == len(jobs), 30)
    fetcher.kill()
    restarted = time.time()
    again = fetching(image, key, stub, switched, tmp_path, "again")
    time.sleep(0.5 * HOUR)  # it waits some seconds for its turn, and would then ask at once
    asked_then = [r for r in stub.requests() if r.kind == "GetPS" and r.at > restarted]
    assert not asked_then
    rig.wait_for(lambda: any(r.kind == "GetPS" and r.at > restarted for r in stub.requests()), 1.5 * HOUR)  # their hour is over
    collector.kill()
    again.kill()


def test_the_programs_go_by_utc_whatever_their_java_machines_take_for_their_zone(image, key, switched, tmp_path):
    """job_info.last_update has no zone. A collector 14 hours ahead would write every job into the future, where no look
    finds it silent; a fetcher 10 hours behind would read it so."""
    stub = rig.Stub(image, key, [world.ran(DONE, world.Run(end=int(time.time()) - 60))], tmp_path)
    collector, fetcher = both(image, key, stub, switched, tmp_path, zones=("Pacific/Kiritimati", "Pacific/Honolulu"))
    tell(collector, DONE, *STARTED, *ENDED)
    rig.wait_for(lambda: row(switched, DONE) and row(switched, DONE)[1:3] == (True, "DONE"), 30)
    ((ahead,),) = switched.rows("SELECT abs(extract(epoch FROM last_update - (now() AT TIME ZONE 'UTC'))) FROM job_info")
    assert ahead < 120
    collector.kill()
    fetcher.kill()
