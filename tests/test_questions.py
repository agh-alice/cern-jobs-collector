"""What `make status` and `make verify` ask the database (scripts/sql), against the collector's real tables."""

from __future__ import annotations

import rig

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


def test_submitted(landing):
    landing.execute(
        "INSERT INTO job_info (job_id, site, job_submit_timestamp) VALUES (1, 'x', 1000000000), (2, 'x', 1000000000), (3, 'x', 1000000000000), (4, 'x', 100), (5, 'x', NULL)"
    )
    landing.execute("INSERT INTO trace (job_id, startedTimestamp) SELECT i, 1000000500000 FROM generate_series(2, 5) i")
    assert answer(landing, "submitted.sql") == ["2"], "3 is in milliseconds, 4 is years before"


def test_newest_change(landing):
    """The new collector's table, as far as the question needs it."""
    landing.execute("CREATE TABLE job_status_changes (job_id bigint, status text, status_time timestamptz, seq bigserial)")
    assert answer(landing, "newest-change.sql") == [""]
    landing.execute("INSERT INTO job_status_changes (job_id, status, status_time) SELECT i, 'RUNNING', now() - i * interval '10 s' FROM generate_series(1, 100) i")
    ((age,),) = [tuple(map(int, answer(landing, "newest-change.sql")))]
    assert 10 <= age <= 13
