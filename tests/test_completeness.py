"""How complete its work is, the program says by the rows in the database, as the first query of section 5 of the runbook does,
and measuring that holds up nothing else. And what its Java machine says about itself."""

from __future__ import annotations

import contextlib
import math
import re
import time
from decimal import ROUND_HALF_UP, Decimal

import rig
from test_rows import check_metrics

RUNBOOK = rig.REPO / "docs/operations/job-details-fetcher.md"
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
    (1, 59, False, False, None, None),  # nothing yet
]
# Not of the last hour, or too recent for it: each of them would change every share.
OTHERS = [(5, minutes, *details) for minutes in (3, 6, 62, 2880) for details in ((False, False, None, None), (True, True, "DONE", 0))]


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


def percent(of_one: float) -> Decimal:
    """Rounded as PostgreSQL rounds in the query."""
    return Decimal(repr(100 * of_one)).quantize(Decimal("0.1"), ROUND_HALF_UP)


def jobs_without_jdl(m: dict[str, float]) -> float:
    return sum(m.get(f'job_details_jobs_waiting{{kind="jdl",backlog="{backlog}"}}', 0) for backlog in ("true", "false"))


def test_the_shares_are_those_of_the_query_in_the_runbook(image, key, landing, tmp_path):
    put(landing, RECENT + OTHERS)
    section = RUNBOOK.read_text().split("\n## 5.")[1].split("\n## ")[0]
    ((jobs, jdl, status, submitted, _still_running, trace_of_ended),) = landing.rows(re.search(r"```sql\n(.*?)```", section, re.DOTALL)[1])
    by_hand = [Decimal(x) for x in ("84.6", "92.3", "91.7", "66.7")]  # 11 of 13, 12 of 13, 11 of 12, 4 of 6
    assert [jobs, jdl, status, submitted, trace_of_ended] == [13, *by_hand], "the query says what the rows were made to say"
    began = time.time()
    fetcher = looking(image, key, landing, tmp_path)
    m = measured(fetcher)
    fetcher.kill()
    assert m["job_details_recent_jobs"] == jobs
    assert [percent(share(m, what)) for what in WHAT] == [jdl, status, submitted, trace_of_ended]
    assert began - 1 <= m["job_details_recent_timestamp_seconds"] <= time.time()


def test_without_such_jobs_the_shares_are_not_a_number(image, key, landing, tmp_path):
    put(landing, OTHERS)
    fetcher = looking(image, key, landing, tmp_path)
    m = measured(fetcher)
    assert m["job_details_recent_jobs"] == 0
    assert all(math.isnan(share(m, what)) for what in WHAT), m
    check_metrics(fetcher.page("metrics"))
    # And where there are jobs, but none that a share is about: none has a submit time, none has ended.
    put(landing, [(2, 10, False, False, None, None)], first=1000)
    m = measured(fetcher, after=m["job_details_recent_timestamp_seconds"])
    assert [m["job_details_recent_jobs"], share(m, "jdl"), share(m, "status")] == [2, 0, 0]
    assert math.isnan(share(m, "submitted")) and math.isnan(share(m, "trace_of_ended")), m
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
        before = jobs_without_jdl(metrics(fetcher))
        put(landing, [(1, 1, False, False, None, None)], first=1000)
        rig.wait_for(lambda: jobs_without_jdl(metrics(fetcher)) == before + 1, 2, 0.05)
        assert landing.rows(waiting)[0][0], "the looks have gone on while the measurement waited"
        rig.wait_for(lambda: "statement timeout" in fetcher.log.read_text(), 10)
        m = metrics(fetcher)
        assert m["job_details_looks_failed_total"] == 1
        assert m["job_details_recent_timestamp_seconds"] == 0 and math.isnan(m["job_details_recent_jobs"])
    assert measured(fetcher)["job_details_recent_jobs"] == 13, "the next one, ten minutes later"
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
    rig.wait_for(lambda: jobs_without_jdl(metrics(fetcher)) > jobs_without_jdl(old), 5)  # the looks, at once
    assert measured(fetcher, after=old["job_details_recent_timestamp_seconds"])["job_details_recent_jobs"] == 14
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
