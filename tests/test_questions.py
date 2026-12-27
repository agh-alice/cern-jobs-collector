"""What `make status` and `make verify` ask the database (scripts/sql) and the fetcher, against the real ones. How the scripts
behave when an answer is bad: tests/fast/test_operation.py."""

from __future__ import annotations

import os
import re
import subprocess
import time

import rig
import world

SQL = rig.REPO / "scripts/sql"


def answer(landing, name: str) -> list[str]:
    """As scripts/cluster.sh asks: fields separated by |."""
    server = landing.server
    command = [server.bin / "psql", "--no-psqlrc", "--quiet", "--tuples-only", "--no-align", "--set=ON_ERROR_STOP=1", "-h", "127.0.0.1", "-p", str(server.port), "-U", "mon_user"]
    options = {"PGOPTIONS": "-c statement_timeout=30s -c default_transaction_read_only=on"}
    return rig.run([*command, "-d", landing.name, "-f", SQL / name], options).strip().split("|")


def test_newest(landing):
    assert answer(landing, "newest.sql") == ["", "0"], "a table without rows"
    landing.execute("INSERT INTO job_info (job_id, site, last_update) SELECT i, 'x', now() - i * interval '10 s' FROM generate_series(3, 100) i")
    age, heard = map(int, answer(landing, "newest.sql"))
    assert 30 <= age <= 33 and heard in (3, 4)


def test_complete(landing):
    """Of ten jobs that have been silent for half an hour, six are complete, two still run, one lacks everything and one its trace."""
    insert = (
        "INSERT INTO job_info (job_id, site, jdl_set, trace_set, status, job_submit_timestamp, last_update) SELECT i, 'x', {}, now() - interval '{}' FROM generate_series({}, {}) i"
    )
    landing.execute(insert.format("true, true, 'DONE', 1", "30 min", 1, 6))
    landing.execute(insert.format("true, false, 'RUNNING', 1", "30 min", 7, 8))
    landing.execute(insert.format("false, false, NULL, NULL", "30 min", 9, 9))
    landing.execute(insert.format("true, false, 'DONE', 0", "30 min", 10, 10))
    landing.execute(insert.format("false, false, NULL, NULL", "2 min", 11, 20))  # has only just reported
    landing.execute(insert.format("false, false, NULL, NULL", "2 hours", 21, 30))
    # a job without a submit time counts as one that lacks it: an average over what is there would have said 88.9
    assert answer(landing, "complete.sql") == ["10", "90.0", "90.0", "80.0", "20.0", "85.7"]


def test_traces_of_an_earlier_run(landing):
    """(job, status, minutes since the last report, minutes between the end of the trace and that report, when it was read)"""
    jobs = [
        (1, "DONE", 60, 10, "after"),  # read since its last report
        (2, "DONE", 60, 120, None),  # from before the note, long after its trace: may have run again
        (3, "DONE", 60, 40, None),  # the same, but not by more than an hour
        (4, "DONE", 60, 120, "after"),  # reported late, and asked about since
        (5, "DONE", 60, 1, "before"),  # has reported since
        (6, "DONE", 2880, 120, None),  # not of the last day
        (7, "ERROR_E", 60, 120, None),  # not DONE
        (8, "DONE", 60, 1, "after"),  # found DONE since its trace was read: it has run again
    ]
    for job, status, reported, ended, read in jobs:
        landing.execute(
            "INSERT INTO job_info (job_id, site, trace_set, status, last_update, trace_read_at) VALUES (%s, 'x', true, %s, now() - %s * interval '1 min', "
            "now() - CASE %s WHEN 'after' THEN 0 WHEN 'before' THEN %s + 1 END * interval '1 min')",
            (job, status, reported, read, reported),
        )
        landing.execute(
            "INSERT INTO trace (job_id, finalTimestamp) SELECT job_id, 1000 * (extract(epoch FROM last_update::timestamptz)::bigint - %s * 60) FROM job_info WHERE job_id = %s",
            (ended, job),
        )
    landing.execute("UPDATE job_info SET status_read_at = now() WHERE job_id = 8")
    assert answer(landing, "earlier-run.sql") == ["6", "33.33"], "2 and 4, of the six DONE ones of the last day"
    assert answer(landing, "traces-out-of-date.sql")[0].split() == ["2", "3", "5", "6", "7", "8"]


def test_submitted(landing):
    landing.execute(
        "INSERT INTO job_info (job_id, site, job_submit_timestamp) VALUES (1, 'x', 1000000000), (2, 'x', 1000000000), (3, 'x', 1000000000000), (4, 'x', 100), (5, 'x', NULL)"
    )
    landing.execute("INSERT INTO trace (job_id, startedTimestamp) SELECT i, 1000000500000 FROM generate_series(2, 5) i")
    assert answer(landing, "submitted.sql") == ["2"], "3 is in milliseconds, 4 is years before"


def test_unnamed_sites(landing):
    """Of the jobs of the last day, the computing elements that their traces name and site_names does not have."""
    landing.execute("INSERT INTO job_info (job_id, last_update) SELECT i, now() - interval '1 hour' FROM generate_series(1, 6) i")
    landing.execute("UPDATE job_info SET last_update = now() - interval '2 days' WHERE job_id = 6")
    assert answer(landing, "unnamed-sites.sql") == [""]
    elements = ("ALICE::New::ARC", "ALICE::New::ARC", "ALICE::FZK::HTC", None, "ALICE::Other::LCG", "ALICE::Old::LCG")
    landing.execute("INSERT INTO trace (job_id, site) SELECT i, element FROM unnest(%s::text[]) WITH ORDINALITY u (element, i)", (list(elements),))
    assert "|".join(answer(landing, "unnamed-sites.sql")).split("\n") == ["ALICE::New::ARC|2", "ALICE::Other::LCG|1"]
    # the runbook's own statements: a name by hand, and the rows that were read before it
    runbook = (rig.REPO / "docs/operations/job-details-fetcher.md").read_text()
    add, fill = (re.search(f"`({start}[^`]*)`", runbook)[1] for start in ("INSERT INTO site_names", "UPDATE job_info j SET site"))
    landing.execute(add.replace("'ALICE::...', '...'", "'ALICE::New::ARC', 'Newly'"))
    landing.execute(fill)
    assert landing.rows("SELECT site FROM job_info ORDER BY job_id") == [("Newly",), ("Newly",), ("FZK_HTC",), (None,), (None,), (None,)]
    assert "|".join(answer(landing, "unnamed-sites.sql")) == "ALICE::Other::LCG|1"


def test_newest_change(landing):
    """The new collector's table, as far as the question needs it."""
    landing.execute("CREATE TABLE job_status_changes (job_id bigint, status text, status_time timestamptz, seq bigserial)")
    assert answer(landing, "newest-change.sql") == [""]
    landing.execute("INSERT INTO job_status_changes (job_id, status, status_time) SELECT i, 'RUNNING', now() - i * interval '10 s' FROM generate_series(1, 100) i")
    ((age,),) = [tuple(map(int, answer(landing, "newest-change.sql")))]
    assert 10 <= age <= 13


def test_queue_values(landing):
    """Of six jobs of the last day that ended, two were written before the columns were there. Jobs that run, and those last
    heard of earlier, do not count."""
    insert = (
        "INSERT INTO job_info (job_id, site, status, last_update, resubmissions, error_code, priority, price) "
        "SELECT i, 'x', %s, now() - %s::interval, %s, %s, %s, %s FROM generate_series(%s, %s) i"
    )
    assert answer(landing, "queue-columns.sql") == ["t"]
    assert answer(landing, "queue-values.sql") == ["0", "", "", "", "", ""]
    landing.execute(insert, ("DONE", "1 hour", 0, None, 0, 1, 1, 2))
    landing.execute(insert, ("ERROR_V", "1 hour", 2, 1, 0, 1, 3, 3))
    landing.execute(insert, ("EXPIRED", "23 hours", 1, None, 7, 0, 4, 4))
    landing.execute(insert, ("DONE", "1 hour", None, None, None, None, 5, 6))  # from before
    landing.execute(insert, ("RUNNING", "1 hour", 1, 1, 1, 1, 7, 7))
    landing.execute(insert, ("DONE", "2 days", 1, 1, 1, 1, 8, 8))
    assert answer(landing, "queue-values.sql") == ["6", "66.7", "33.3", "16.7", "16.7", "50.0"]


def test_queue_columns_of_a_fetcher_that_is_older(server):
    with server.database() as landing:  # as MLClient makes it
        assert answer(landing, "queue-columns.sql") == ["f"]


def test_status_and_verify_against_the_real_programs(image, key, landing, tmp_path):
    """The scripts themselves. In place of kubectl something that runs here what it is told to run in a pod."""
    jobs = world.make(20, time.time() - 3600, 1, (10, 20), troubles={})
    landing.execute("INSERT INTO job_info (job_id, site, last_update) SELECT unnest(%s), 'Made-Up', now() - interval '8 min'", ([j.id for j in jobs],))
    fetcher = rig.Fetcher(image, key, rig.Stub(image, key, jobs, tmp_path).port, landing, tmp_path, "fetcher", 120, 8, 60)
    rig.wait_for(lambda: landing.rows("SELECT count(*) FROM job_info WHERE jdl_set AND trace_set AND status IS NOT NULL") == [(20,)], 60)
    landing.execute("INSERT INTO job_info (job_id, site) VALUES (1, 'Made-Up')")  # the newest report
    kubectl = tmp_path / "bin/kubectl"
    kubectl.parent.mkdir()
    kubectl.write_text(f"""#!/bin/bash
case "$*" in
  'config '*) echo https://cluster.example ;;
  *'--output=name'*component=collector*) ;;
  *'--output=name'*component=*) all="$*"; echo "deployment.apps/${{all##*component=}}" ;;
  *' get deployment '*--output=name) echo here ;;
  *readyReplicas*) echo '1|1' ;;
  *' get pods '*) echo a-pod ;;
  *' -- '*) while [ "$1" != -- ]; do shift; done; shift; STATE_DIR={fetcher.state} exec "${{@/:9404/:{fetcher.metrics_port}}}" ;;
  *) exit 1 ;;
esac
""")
    kubectl.chmod(0o755)
    login = {"PGHOST": "127.0.0.1", "PGPORT": str(landing.server.port), "PGUSER": "mon_user", "PGDATABASE": landing.name}
    env = {**os.environ, **login, "PATH": f"{kubectl.parent}:{landing.server.bin}:{os.environ['PATH']}", "NAMESPACE": "jobs", "KUBECONFIG": ""}

    def says(script: str) -> tuple[int, str]:
        result = subprocess.run([rig.REPO / "scripts" / script], env=env, capture_output=True, text=True)
        return result.returncode, result.stdout + result.stderr

    code, said = says("status.sh")
    assert code == 0 and re.search(r"fetcher: may ask [\d.]+ times a second of at most 120\n  jdl: [01] wait, 0 more", said) and "All is well." in said, said
    # the traces of the made-up jobs begin more than an hour before the jobs were submitted
    code, said = says("verify.sh")
    assert code == 1 and "20 jobs were submitted after they started" in said, said
    landing.execute("UPDATE job_info j SET job_submit_timestamp = t.startedTimestamp / 1000 - 60 FROM trace t WHERE t.job_id = j.job_id")
    code, said = says("verify.sh")
    assert code == 0 and "Of 20 jobs" in said and "100.0 %  of those that ended have their trace" in said, said
    assert re.search(r"Of \d+ DONE jobs of the last day with a trace, [\d.]+ % have one that ended more than an hour before", said), said
    assert re.search(r"Of 20 jobs of the last day that ended, 100\.0 % have had a status written with what CERN's queue says", said), said
    fetcher.kill()
