"""How complete its work is, the program says by the rows in the database, and measuring that holds up nothing else. And what
its Java machine says about itself."""

from __future__ import annotations

import contextlib
import math
import re
import time
from decimal import ROUND_HALF_UP, Decimal

import rig
from test_rows import check_metrics

FASTER = 30  # ten minutes are 20 seconds here, and the 30 seconds a measurement may take are 3
WHAT = ("jdl", "status", "submitted", "trace_of_ended")

# (how many, minutes since the last report, jdl_set, trace_set, status, job_submit_timestamp)
RECENT = [
    (3, 10, True, True, "DONE", 1000),
    (2, 20, True, False, "ERROR_E", 1000),  # ended, and lacks its trace
    (1, 8, False, True, "DONE", 0),  # a submit time of 0 is none
    (2, 30, True, False, "RUNNING", 1000),  # silent, not ended: says nothing about traces
    (1, 30, True, False, "WAITING", 1000),
    (1, 30, True, False, "ASSIGNED", 1000),
    (1, 30, True, False, "STARTED", 1000),
    (1, 30, True, False, "SAVING", 1000),
    (1, 30, True, False, "ZOMBIE", 1000),  # CERN has lost touch with it, and it may come back
    (1, 40, True, True, "DONE", None),  # no submit time at all: it lacks it, as much as with 0
    (1, 50, False, False, None, None),  # nothing yet: no status, no submit time, and nothing says that it has ended
]
# Not of the last hour, or too recent for it: each of them would change every share.
OTHERS = [(5, minutes, *details) for minutes in (3, 5, 62, 2880) for details in ((False, False, None, None), (True, True, "DONE", 0))]


def put(landing, rows, first=1):
    for count, minutes, jdl, trace, status, submitted in rows:
        landing.execute(
            "INSERT INTO job_info (job_id, site, last_update, jdl_set, trace_set, status, job_submit_timestamp) "
            "SELECT %s + i, 'Made-Up', now() - %s * interval '1 minute', %s, %s, %s, %s FROM generate_series(0, %s - 1) i",
            (first, minutes, jdl, trace, status, submitted, count),
        )
        first += count


def looking(image, key, landing, tmp_path, name="fetcher", options=()) -> rig.Fetcher:
    """With a limit of 0: it looks at the database, asks nobody (nothing listens there) and changes no row."""
    return rig.Fetcher(image, key, rig.free_port(), landing, tmp_path, name, 0, 0, FASTER, options)


def metrics(fetcher) -> dict[str, float]:
    with contextlib.suppress(OSError):  # not serving yet
        return fetcher.metrics()
    return {}


def measured(fetcher, after: float = 0) -> dict[str, float]:
    """The metrics, once it has measured (again, after that time)."""
    return rig.wait_for(lambda: (m := metrics(fetcher)).get("job_details_recent_timestamp_seconds", 0) > after and m, 40)


def share(m: dict[str, float], what: str) -> float:
    return m[f'job_details_recent_share{{what="{what}"}}']


def jobs_without_jdl(m: dict[str, float]) -> float:
    return sum(m.get(f'job_details_jobs_waiting{{kind="jdl",backlog="{backlog}"}}', 0) for backlog in ("true", "false"))


def test_the_program_asks_what_make_verify_asks(landing):
    """One question, two queries: Fetcher.RECENT and scripts/sql/complete.sql. For the same rows they must say the same."""
    source = (rig.REPO / "src/Fetcher.java").read_text()
    ours = "".join(re.findall(r'"([^"]*)"', source.split("String RECENT = ")[1].split(";\n")[0]))
    theirs = (rig.REPO / "scripts/sql/complete.sql").read_text()

    def percent(share):  # as their round(100.0 * ..., 1)
        return None if share is None else (100 * share).quantize(Decimal("0.1"), ROUND_HALF_UP)

    def both() -> list:
        ((jobs, *shares),) = landing.rows(ours)
        ((their_jobs, jdl, status, submitted, _still_running, trace_of_ended),) = landing.rows(theirs)
        assert [jobs, *map(percent, shares)] == [their_jobs, jdl, status, submitted, trace_of_ended]
        return [jobs, *map(percent, shares)]

    put(landing, RECENT + OTHERS)
    assert both() == [15, *map(Decimal, ("86.7", "93.3", "80.0", "71.4"))]
    landing.execute("DELETE FROM job_info")
    put(landing, [(2, 10, False, False, None, None)])
    assert both() == [2, 0, 0, 0, None], "none has a status or a submit time, and none has ended"


def test_the_shares_of_known_rows(image, key, landing, tmp_path):
    put(landing, RECENT + OTHERS)
    began = time.time()
    fetcher = looking(image, key, landing, tmp_path)
    m = measured(fetcher)
    fetcher.kill()
    assert m["job_details_recent_jobs"] == 15
    # of 15; of 15; of 15, those without a submit time among them; and of the 7 that have ended
    assert [share(m, what) for what in WHAT] == [round(x, 6) for x in (13 / 15, 14 / 15, 12 / 15, 5 / 7)]
    assert began - 1 <= m["job_details_recent_timestamp_seconds"] <= time.time()


def test_without_such_jobs_the_shares_are_not_a_number(image, key, landing, tmp_path):
    put(landing, OTHERS)
    fetcher = looking(image, key, landing, tmp_path)
    m = measured(fetcher)
    assert m["job_details_recent_jobs"] == 0
    assert all(math.isnan(share(m, what)) for what in WHAT), m
    check_metrics(fetcher.page("metrics"))
    # Jobs without a status or a submit time lack them: 0, not left out. But none has ended, so nothing to say about traces.
    put(landing, [(2, 10, False, False, None, None)], first=1000)
    m = measured(fetcher, after=m["job_details_recent_timestamp_seconds"])
    assert [m["job_details_recent_jobs"], share(m, "jdl"), share(m, "status"), share(m, "submitted")] == [2, 0, 0, 0]
    assert math.isnan(share(m, "trace_of_ended")), m
    check_metrics(fetcher.page("metrics"))
    fetcher.kill()


def test_only_the_fetcher_at_work_measures(image, key, landing, tmp_path):
    put(landing, RECENT)
    first = looking(image, key, landing, tmp_path, "first")
    measured(first)
    second = looking(image, key, landing, tmp_path, "second")
    rig.wait_for(lambda: "another fetcher is at work" in second.log.read_text(), 30)
    time.sleep(3)
    m = metrics(second)
    first.kill()
    second.kill()
    # not measured is not 0 jobs
    assert m["job_details_recent_timestamp_seconds"] == 0
    assert math.isnan(m["job_details_recent_jobs"]) and all(math.isnan(share(m, what)) for what in WHAT), m


def test_a_measurement_that_takes_too_long_holds_up_no_look(image, key, landing, tmp_path):
    """The measuring query, and no other, is made to wait for a lock that the test holds."""
    put(landing, RECENT)
    landing.execute("ALTER TABLE job_info RENAME TO job_info_behind")
    landing.execute(
        "CREATE FUNCTION wait_if_measured() RETURNS boolean LANGUAGE plpgsql VOLATILE AS $$ BEGIN "
        "IF current_query() LIKE '%%avg(%%' THEN PERFORM pg_advisory_xact_lock_shared(1); END IF; RETURN true; END $$"
    )
    landing.execute("CREATE VIEW job_info AS SELECT * FROM job_info_behind WHERE wait_if_measured()")
    waiting = "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event = 'advisory'"
    with contextlib.closing(landing.connect()) as holder:
        holder.cursor().execute("SELECT pg_advisory_lock(1)")
        fetcher = looking(image, key, landing, tmp_path)
        rig.wait_for(lambda: landing.rows(waiting)[0][0], 30, 0.05)
        rig.wait_for(lambda: jobs_without_jdl(metrics(fetcher)) == 2, 2, 0.05)  # two of RECENT have none
        put(landing, [(1, 1, False, False, None, None)], first=1000)
        rig.wait_for(lambda: jobs_without_jdl(metrics(fetcher)) == 3, 2, 0.05)
        assert landing.rows(waiting)[0][0], "the looks have gone on while the measurement waited"
        rig.wait_for(lambda: "statement timeout" in fetcher.log.read_text(), 10)
        m = metrics(fetcher)
        assert m["job_details_looks_failed_total"] == 1
        assert m["job_details_recent_timestamp_seconds"] == 0 and math.isnan(m["job_details_recent_jobs"])
    assert measured(fetcher)["job_details_recent_jobs"] == 15, "the next one, ten minutes later"
    assert fetcher.page("healthz") == "true"
    fetcher.kill()


def test_a_locked_table_is_counted_and_the_old_values_stay(image, key, landing, tmp_path):
    put(landing, RECENT)
    fetcher = looking(image, key, landing, tmp_path)
    old = measured(fetcher)
    with contextlib.closing(landing.connect()) as holder:
        holder.autocommit = False
        holder.cursor().execute("LOCK TABLE job_info IN ACCESS EXCLUSIVE MODE")
        rig.wait_for(lambda: re.search(r"a look at the database failed, SELECT count\(\*\), avg.*statement timeout", fetcher.log.read_text()), 40)
        m = metrics(fetcher)
        assert m["job_details_looks_failed_total"] >= 1
        assert {k: v for k, v in m.items() if "recent" in k} == {k: v for k, v in old.items() if "recent" in k}
        holder.rollback()
    put(landing, [(1, 10, False, False, None, None)], first=1000)
    rig.wait_for(lambda: jobs_without_jdl(metrics(fetcher)) == 3, 5)  # the looks, at once
    assert measured(fetcher, after=old["job_details_recent_timestamp_seconds"])["job_details_recent_jobs"] == 16
    fetcher.kill()


def test_what_the_java_machine_says_about_itself(image, key, landing, tmp_path):
    began = time.time()
    fetcher = looking(image, key, landing, tmp_path, options=["-Xmn4m"])  # so little room for new things that it has to clean
    m = measured(fetcher)
    page = fetcher.page("metrics")
    fetcher.kill()
    assert began - 1 <= m["job_details_start_timestamp_seconds"] <= time.time()
    assert 0 < m["job_details_heap_used_bytes"] <= m["job_details_heap_max_bytes"] <= 1 << 30  # the rig gives it 1 GB
    assert 0 < m["job_details_gc_seconds_total"] < time.time() - began
    check_metrics(page)
