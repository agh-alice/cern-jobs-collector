"""Our side of the database: the indexes, and what they do to the collector's writes."""

from __future__ import annotations

import contextlib
import re
import subprocess
import threading
import time

import psycopg2
import pytest
import rig

LOOKS = (rig.REPO / "src/Fetcher.java").read_text()


def test_indexes_serve_the_looks_and_leave_the_collectors_updates_cheap(server, landing):
    landing.execute(
        "INSERT INTO job_info (job_id, site, jdl_set, trace_set, status, last_update) "
        "SELECT i, 'x', i % 100 <> 0, i % 100 <> 0, CASE WHEN i % 100 = 1 THEN 'ERROR_E' ELSE 'DONE' END, now() - interval '10 min' FROM generate_series(1, 100000) i"
    )
    landing.execute("VACUUM ANALYZE job_info")
    for missing, index in (
        ("jdl_set IS FALSE", "job_info_no_jdl_idx"),
        ("trace_set IS FALSE", "job_info_no_trace_idx"),
        ("trace_set IS TRUE AND status IS DISTINCT FROM 'DONE'", "job_info_not_done_idx"),
    ):
        assert missing in LOOKS, "not what the program asks"
        plan = "\n".join(r[0] for r in landing.rows(f"EXPLAIN SELECT job_id, 0 FROM job_info WHERE {missing} AND last_update > now() - '1 day'::interval"))
        assert index in plan, plan
    # HOT: an update that needs no change of any index. One look at last_update in an index, and there are none.
    landing.execute("ALTER TABLE job_info SET (fillfactor = 50)")
    landing.execute("VACUUM FULL job_info")
    landing.execute("INSERT INTO job_info (job_id, site) SELECT generate_series(1, 1000), 'x' ON CONFLICT (job_id) DO UPDATE SET last_update = now()")
    landing.execute("SELECT pg_stat_force_next_flush()")
    ((updated, hot),) = landing.rows("SELECT n_tup_upd, n_tup_hot_upd FROM pg_stat_user_tables WHERE relname = 'job_info'")
    assert (updated, hot) == (1000, 1000)


def test_index_script_can_run_again_and_replaces_a_broken_index(server, landing):
    rig.psql(landing, rig.INDEXES)
    with_oid = "SELECT indexrelid, indisvalid FROM pg_index WHERE indexrelid = 'job_info_no_jdl_idx'::regclass"
    ((oid, valid),) = landing.rows(with_oid)
    assert valid
    admin = server.connect(landing.name, "postgres")
    admin.cursor().execute(f"UPDATE pg_index SET indisvalid = false WHERE indexrelid = {oid}")  # as after an interrupted CREATE INDEX CONCURRENTLY
    admin.close()
    rig.psql(landing, rig.INDEXES)
    ((new_oid, valid),) = landing.rows(with_oid)
    assert valid and new_oid != oid


COLUMNS = "SELECT attname, format_type(atttypid, atttypmod), attnotnull FROM pg_attribute WHERE attrelid = 'job_info'::regclass AND attnum > 0 ORDER BY attnum"
NOTES = [(name, "timestamp with time zone", False) for name in ("status_read_at", "trace_read_at")]
QUEUED = [(name, "integer", False) for name in ("resubmissions", "error_code", "priority")] + [("price", "real", False)]
ADDED = NOTES + QUEUED
UNCOMMENTED = "SELECT attname FROM pg_attribute WHERE attrelid = 'job_info'::regclass AND attname = ANY(%s) AND col_description(attrelid, attnum) IS NULL"


def ours(before: list[tuple]) -> list[tuple]:
    """MLClient's columns as the index script leaves them: site may be NULL, and the fetcher's columns more."""
    assert ("site", "character varying(255)", True) in before
    return [(name, kind, not_null and name != "site") for name, kind, not_null in before] + ADDED


def test_the_names_of_the_sites_are_added_where_missing_and_never_changed(server):
    with server.database() as landing:
        rig.psql(landing, rig.TABLES)
        names = "SELECT trace_site, site FROM site_names ORDER BY 1"
        all_names = landing.rows(names)
        assert len(all_names) == 68 and ("ALICE::FZK::HTC", "FZK_HTC") in all_names
        landing.execute("DELETE FROM site_names WHERE trace_site = 'ALICE::UiB::SLURM'")
        landing.execute("UPDATE site_names SET site = 'by hand' WHERE trace_site = 'ALICE::FZK::HTC'")
        # somebody who reads and changes it meanwhile keeps the step no longer than it takes
        other = landing.connect()
        other.autocommit = False
        other.cursor().execute("UPDATE site_names SET site = site WHERE trace_site = 'ALICE::Bari::HTC'")
        began = time.monotonic()
        rig.psql(landing, rig.TABLES)
        assert time.monotonic() - began < 2
        other.rollback()
        other.close()
        assert landing.rows(names) == sorted({**dict(all_names), "ALICE::FZK::HTC": "by hand"}.items())
        assert landing.rows("SELECT obj_description('site_names'::regclass) LIKE 'The site of each computing element%%'") == [(True,)]


def holding(server, landing, name="the-nightly", table="job_info"):
    """Somebody who reads a table in a transaction that stays open, as the nightly does."""
    reader = psycopg2.connect(host="127.0.0.1", port=server.port, dbname=landing.name, user="mon_user", application_name=name)
    reader.cursor().execute(f"LOCK TABLE {table} IN ACCESS SHARE MODE")
    return reader


def test_the_columns_are_added_once_and_without_a_lock_when_they_are_there(server):
    """To a table as MLClient makes it, with rows in it."""
    with server.database() as landing:
        landing.execute("INSERT INTO job_info (job_id, site) VALUES (1, 'x')")
        before = landing.rows(COLUMNS)
        rig.psql(landing, rig.INDEXES)
        assert landing.rows(COLUMNS) == ours(before)
        assert landing.rows("SELECT status_read_at, trace_read_at FROM job_info") == [(None, None)]
        assert landing.rows(UNCOMMENTED, ([name for name, _, _ in ADDED],)) == []
        of_trace = "SELECT col_description('trace'::regclass, attnum) FROM pg_attribute WHERE attrelid = 'trace'::regclass AND attname IN ('requestedttl', 'masterjobid')"
        assert [comment.endswith("-1: not known here; the job's description has it") for (comment,) in landing.rows(of_trace)] == [True, True]
        # they are there: nothing to add, and nothing to wait for
        reader = holding(server, landing)
        began = time.monotonic()
        rig.psql(landing, rig.INDEXES)
        assert time.monotonic() - began < 2
        reader.close()
        assert landing.rows(COLUMNS) == ours(before)


def test_a_table_that_has_the_columns_already_gets_a_site_that_may_be_null(server):
    """An installation that has had the fetcher for a while."""
    with server.database() as landing:
        before = landing.rows(COLUMNS)
        landing.execute("ALTER TABLE job_info ADD COLUMN status_read_at timestamptz, ADD COLUMN trace_read_at timestamptz")
        rig.psql(landing, rig.INDEXES)
        assert landing.rows(COLUMNS) == ours(before)


def test_a_table_as_the_release_before_left_it_gets_the_columns_of_what_the_queue_says(server):
    """0.7.1: the two notes, and a site that may be NULL. That is when the step has returned early until now. MLClient writes
    its rows as before, whether the columns are there or not."""
    insert = "INSERT INTO job_info (job_id, site) VALUES (%s, 'x') ON CONFLICT (job_id) DO UPDATE SET last_update = now()"  # as MLClient
    with server.database() as landing:
        before = landing.rows(COLUMNS)
        landing.execute("ALTER TABLE job_info ADD COLUMN status_read_at timestamptz, ADD COLUMN trace_read_at timestamptz, ALTER COLUMN site DROP NOT NULL")
        landing.execute("COMMENT ON COLUMN job_info.status_read_at IS 'as an older version said'")
        landing.execute(insert, (1,))
        reader = holding(server, landing)
        release = threading.Timer(5, reader.close)
        release.start()
        with used(landing) as longest:
            rig.psql(landing, rig.INDEXES)
        release.join()
        assert longest[0] < 3, "the others queue behind a try, which is 2 s"
        assert landing.rows(COLUMNS) == ours(before)
        assert landing.rows(UNCOMMENTED, ([name for name, _, _ in ADDED],)) == []
        # no default, as for every column added later: NULL says that a row was written before
        defaults = (
            "SELECT attname FROM pg_attrdef d JOIN pg_attribute a ON a.attrelid = d.adrelid AND a.attnum = d.adnum WHERE adrelid = 'job_info'::regclass AND attname = ANY(%s)"
        )
        assert landing.rows(defaults, ([name for name, _, _ in ADDED],)) == []
        ((note,),) = landing.rows("SELECT col_description('job_info'::regclass, attnum) FROM pg_attribute WHERE attrelid = 'job_info'::regclass AND attname = 'status_read_at'")
        assert "resubmissions, error_code, priority and price" in note
        landing.execute(insert, (1,))
        landing.execute(insert, (3,))
        assert landing.rows("SELECT resubmissions, error_code, priority, price FROM job_info WHERE job_id IN (1, 3)") == [(None,) * 4] * 2


def test_the_tables_are_made_where_mlclient_never_was(server):
    with server.database(tables=False) as empty, server.database() as mlclients:
        for _ in range(2):  # and again, as at every start
            rig.psql(empty, rig.TABLES)
            rig.psql(empty, rig.INDEXES)
        rig.psql(mlclients, rig.INDEXES)
        for table in ("job_info", "mon_jdls", "trace"):
            columns = COLUMNS.replace("'job_info'", f"'{table}'")
            assert empty.rows(columns) == mlclients.rows(columns), table
        indexes = "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' ORDER BY 1"
        ours = {("mon_jdls_job_id_idx",), ("site_names_pkey",), ("trace_usage_pkey",), ("trace_text_pkey",), ("trace_text_dictionary_pkey",)}
        assert set(empty.rows(indexes)) == set(mlclients.rows(indexes)) | ours
        # what each column of trace_usage holds, and in which unit, the database says itself
        described = "SELECT attname FROM pg_attribute WHERE attrelid = 'trace_usage'::regclass AND attnum > 0 AND col_description(attrelid, attnum) IS NULL"
        assert empty.rows(described) == [] and empty.rows("SELECT obj_description('trace_usage'::regclass) LIKE '%%last run%%'") == [(True,)]
        # where the tables are there, the step takes no lock on them
        holder = psycopg2.connect(host="127.0.0.1", port=server.port, dbname=empty.name, user="mon_user")
        holder.cursor().execute("LOCK TABLE job_info, mon_jdls, trace, trace_usage, trace_text, trace_text_dictionary IN ACCESS EXCLUSIVE MODE")
        began = time.monotonic()
        rig.psql(empty, rig.TABLES)
        assert time.monotonic() - began < 2
        holder.close()


def test_a_new_text_reaches_a_table_that_is_there(server):
    says = "SELECT col_description('trace_usage'::regclass, attnum) FROM pg_attribute WHERE attrelid = 'trace_usage'::regclass AND attname = 'cpu_seconds'"
    with server.database(tables=False) as landing:
        rig.psql(landing, rig.TABLES)
        ((right,),) = landing.rows(says)
        assert "the last value less the first" in right
        landing.execute("INSERT INTO trace_usage VALUES (1, '{5}', '{5}', '{90}', '{4.5}', '{1}', '{100}', '{100}', '{0}')")
        landing.execute("COMMENT ON COLUMN trace_usage.cpu_seconds IS 'as an older version said'")
        # somebody holds the table: the old text stays for this time, and the step goes on
        holder = psycopg2.connect(host="127.0.0.1", port=server.port, dbname=landing.name, user="mon_user")
        holder.cursor().execute("LOCK TABLE trace_usage IN ACCESS EXCLUSIVE MODE")
        began = time.monotonic()
        rig.psql(landing, rig.TABLES)
        assert time.monotonic() - began < 5 and landing.rows(says) == [("as an older version said",)]
        holder.close()
        rig.psql(landing, rig.TABLES)
        assert landing.rows(says) == [(right,)] and landing.rows("SELECT job_id, cpu_seconds FROM trace_usage") == [(1, [4.5])]


REPORTS = ("INSERT INTO job_info (job_id, site) VALUES (2, 'x') ON CONFLICT (job_id) DO UPDATE SET last_update = now()", "SELECT count(*) FROM job_info")
#: a row as the fetcher of 0.7.1 writes it, also over one that is there
COURSE = (
    "INSERT INTO trace_usage (job_id, run_seconds, core_seconds, cpu_percent, cpu_seconds, memory_percent, rss_mb, virtual_mb, disk_mb) "
    "VALUES (2, '{5}', '{5}', '{90}', '{4.5}', '{1}', '{100}', '{100}', '{0}') ON CONFLICT (job_id) DO UPDATE SET run_seconds = excluded.run_seconds"
)


@contextlib.contextmanager
def used(landing, statements=REPORTS):
    """Reads and writes a table all the time, as the collector does, and notes the longest any of it has taken."""
    longest, stop = [0.0], threading.Event()

    def use():
        with contextlib.closing(landing.connect()) as conn, conn.cursor() as cur:
            while not stop.is_set():
                began = time.monotonic()
                for statement in statements:
                    cur.execute(statement)
                longest[0] = max(longest[0], time.monotonic() - began)
                time.sleep(0.05)

    thread = threading.Thread(target=use)
    thread.start()
    try:
        yield longest
    finally:
        stop.set()
        thread.join()


def test_a_table_that_is_held_for_more_than_one_try_gets_the_columns_all_the_same(server):
    with server.database() as landing:
        before = landing.rows(COLUMNS)
        reader = holding(server, landing)
        release = threading.Timer(5, reader.close)
        release.start()
        began = time.monotonic()
        with used(landing) as longest:
            rig.psql(landing, rig.INDEXES)
        release.join()
        assert time.monotonic() - began > 5, "it had to wait"
        assert landing.rows(COLUMNS) == ours(before)
        assert 1 < longest[0] < 3, "the others queue behind a try, which is 2 s"


def test_a_table_that_stays_held_ends_it_with_who_holds_it(server):
    """Five tries, at least 10 s apart, and no more: the pod starts it again."""
    with server.database() as landing:
        before = landing.rows(COLUMNS)
        reader = holding(server, landing)
        began = time.monotonic()
        with used(landing) as longest, pytest.raises(subprocess.CalledProcessError) as failed:
            rig.psql(landing, rig.INDEXES)
        assert 5 * 2 + 4 * 10 <= time.monotonic() - began < 120
        assert longest[0] < 3, "whoever reads and writes meanwhile is held up for 2 s at most"
        said = failed.value.stderr
        assert "could not add the job details fetcher's columns to job_info" in said, said
        assert "Held by: the-nightly (idle in transaction, AccessShareLock on job_info)" in said and "Kubernetes starts this step again" in said, said
        assert said.count("try ") == 5 and "LOCK TABLE" not in said, said
        assert landing.rows(COLUMNS) == before
        reader.close()


@pytest.mark.parametrize("there, kind", [(name, kind) for name, kind, _ in ADDED], ids=[name for name, _, _ in ADDED])
def test_with_only_one_of_the_columns_there_the_others_are_added(server, there, kind):
    with server.database() as landing:
        before = landing.rows(COLUMNS)
        landing.execute(f"ALTER TABLE job_info ADD COLUMN {there} {kind}")
        rig.psql(landing, rig.INDEXES)
        assert sorted(landing.rows(COLUMNS)) == sorted(ours(before))


USAGE_BEFORE = (
    "CREATE TABLE trace_usage (job_id bigint PRIMARY KEY, run_seconds integer[] NOT NULL, core_seconds integer[] NOT NULL, cpu_percent real[] NOT NULL, "
    "cpu_seconds real[] NOT NULL, memory_percent real[] NOT NULL, rss_mb real[] NOT NULL, virtual_mb real[] NOT NULL, disk_mb integer[] NOT NULL)"
)  # as 0.7.1 made it
GREATEST = [("rss_max_mb", "real[]", False), ("virtual_max_mb", "real[]", False), ("disk_max_mb", "integer[]", False)]


def test_a_table_of_courses_that_is_there_gets_the_lists_of_the_greatest_null_in_its_rows(server):
    """NULL says: written before these columns were there. So there is no default, which would hold rows back in whoever
    deletes by what a row says."""
    of_usage = COLUMNS.replace("'job_info'", "'trace_usage'")
    with server.database(tables=False) as landing:
        landing.execute(USAGE_BEFORE)
        landing.execute("COMMENT ON TABLE trace_usage IS 'as an older version said'")
        landing.execute(COURSE)
        before = landing.rows(of_usage)
        for _ in range(2):  # and again, as at every start
            rig.psql(landing, rig.TABLES)
        assert landing.rows(of_usage) == before + GREATEST
        assert landing.rows("SELECT rss_max_mb, virtual_max_mb, disk_max_mb, run_seconds FROM trace_usage") == [(None, None, None, [5])]
        assert landing.rows("SELECT count(*) FROM pg_attrdef WHERE adrelid = 'trace_usage'::regclass") == [(0,)]
        described = "SELECT attname FROM pg_attribute WHERE attrelid = 'trace_usage'::regclass AND attnum > 0 AND col_description(attrelid, attnum) IS NULL"
        assert landing.rows(described) == [] and landing.rows("SELECT obj_description('trace_usage'::regclass) LIKE '%%rss_max_mb%%'") == [(True,)]
        landing.execute(COURSE)  # the fetcher of before, after a release has been taken back
        assert landing.rows("SELECT rss_max_mb FROM trace_usage") == [(None,)]


def test_a_table_of_courses_that_is_held_for_a_while_gets_the_lists_all_the_same(server):
    with server.database(tables=False) as landing:
        landing.execute(USAGE_BEFORE)
        reader = holding(server, landing, table="trace_usage")
        release = threading.Timer(5, reader.close)
        release.start()
        began = time.monotonic()
        with used(landing, (COURSE,)) as longest:
            rig.psql(landing, rig.TABLES)
        release.join()
        assert time.monotonic() - began > 5, "it had to wait"
        assert landing.rows(COLUMNS.replace("'job_info'", "'trace_usage'"))[-3:] == GREATEST
        assert 1 < longest[0] < 3, "the others queue behind a try, which is 2 s"


def test_a_table_of_courses_that_stays_held_ends_the_step_with_who_holds_it(server):
    """Without the lists the fetcher's statement would be refused and no course written: the step fails, and the pod
    starts it again."""
    with server.database(tables=False) as landing:
        landing.execute(USAGE_BEFORE)
        before = landing.rows(COLUMNS.replace("'job_info'", "'trace_usage'"))
        reader = holding(server, landing, table="trace_usage")
        began = time.monotonic()
        with used(landing, (COURSE,)) as longest, pytest.raises(subprocess.CalledProcessError) as failed:
            rig.psql(landing, rig.TABLES)
        assert 5 * 2 + 4 * 10 <= time.monotonic() - began < 120
        assert longest[0] < 3, "whoever writes meanwhile is held up for 2 s at most"
        said = failed.value.stderr
        assert "could not add the columns rss_max_mb, virtual_max_mb and disk_max_mb to trace_usage" in said, said
        assert "Held by: the-nightly (idle in transaction, AccessShareLock on trace_usage)" in said and "Kubernetes starts this step again" in said, said
        assert said.count("try ") == 5 and "LOCK TABLE" not in said, said
        assert landing.rows(COLUMNS.replace("'job_info'", "'trace_usage'")) == before
        reader.close()


def test_a_new_text_reaches_the_comments_on_trace(server, landing):
    """The greatest of memory in trace is that of the lines, which the peak between two can be above: the database says so."""
    says = "SELECT col_description('trace'::regclass, attnum) FROM pg_attribute WHERE attrelid = 'trace'::regclass AND attname = %s"
    for column, list_ in (("maxrss", "trace_usage.rss_max_mb"), ("maxvirt", "trace_usage.virtual_max_mb")):
        ((note,),) = landing.rows(says, (column,))
        assert "greatest" in note and "the peak between two lines can be higher" in note and list_ in note, note
    landing.execute("COMMENT ON COLUMN trace.maxRSS IS 'as an older version said'")
    rig.psql(landing, rig.INDEXES)
    assert "trace_usage.rss_max_mb" in landing.rows(says, ("maxrss",))[0][0]


def test_whoever_holds_trace_keeps_no_column_away(server):
    """Its comments wait for the next start."""
    comments = "SELECT count(col_description('trace'::regclass, attnum)) FROM pg_attribute WHERE attrelid = 'trace'::regclass AND attnum > 0"
    with server.database() as landing:
        before = landing.rows(COLUMNS)
        holder = psycopg2.connect(host="127.0.0.1", port=server.port, dbname=landing.name, user="mon_user")
        holder.cursor().execute("LOCK TABLE trace IN ACCESS EXCLUSIVE MODE")
        rig.psql(landing, rig.INDEXES)
        assert landing.rows(COLUMNS) == ours(before)
        holder.close()
        assert landing.rows(comments) == [(0,)]
        rig.psql(landing, rig.INDEXES)
        assert landing.rows(comments) == [(5,)]


def test_the_collectors_sign_of_life(server, landing):
    """The probe in mlclient.yaml and the metric for LandingWritesStalled (datalake-v2). HOT updates were neither: while anybody holds a
    snapshot, as the nightly does, there are hardly any (98% before, 4% after a minute, on the real table)."""
    probe = re.search(r'"(select exists \(.*?)"', (rig.CHART / "templates/mlclient.yaml").read_text())[1]
    count = (rig.HERE / "jobs_heard_of.sql").read_text()
    admin = server.connect(landing.name, "postgres")
    exporter = admin.cursor()
    exporter.execute("CREATE ROLE exporter IN ROLE pg_monitor; SET ROLE exporter")

    def signs():
        exporter.execute(count)
        return landing.rows(probe)[0][0], exporter.fetchone()[0]

    landing.execute("INSERT INTO job_info (job_id, site, last_update) SELECT generate_series(1, 1000), 'x', now() - interval '2 min'")
    nightly = server.connect(landing.name, "postgres")
    nightly.autocommit = False
    nightly.cursor().execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ; SELECT count(*) FROM job_info")
    landing.execute("UPDATE job_info SET jdl_set = true, trace_set = true, status = 'DONE'")  # the fetcher
    assert signs() == (False, 0)
    # the collector, with the oldest job number there is
    landing.execute("INSERT INTO job_info (job_id, site) VALUES (1, 'x') ON CONFLICT (job_id) DO UPDATE SET last_update = now()")
    assert signs() == (True, 1)
    # The table grows by a million a day, so neither may read more than the newest 100,000 of it. An index scan, not a sort.
    landing.execute("INSERT INTO job_info (job_id, site, last_update) SELECT generate_series(1001, 400000), 'x', now() - interval '2 min'")
    landing.execute("ANALYZE job_info")
    for query in (probe, count):
        plan = "\n".join(row[0] for row in landing.rows(f"EXPLAIN ANALYZE\n{query}"))
        assert "Index Scan Backward using job_info_pkey" in plan and "Seq Scan" not in plan and "rows=100000" in plan, plan
    assert signs() == (False, 0), "the oldest job of 400,000 does not count"
    nightly.close()
    admin.close()


def test_a_vanished_fetcher_loses_its_lock_after_a_minute(server, landing):
    """Linux goes by tcp_user_timeout where it is set, as in our database, and not by the number of keepalives."""
    source = (rig.REPO / "src/Landing.java").read_text()
    options = "".join(re.findall(r'"([^"]*)"', re.search(r'"options", (.*?)\);', source, re.S)[1]))
    conn = psycopg2.connect(host="127.0.0.1", port=server.port, dbname=landing.name, user="mon_user", options=options)
    cur = conn.cursor()
    values = {}
    for name in ("idle", "interval", "count"):
        cur.execute(f"SHOW tcp_keepalives_{name}")
        values[name] = int(cur.fetchone()[0])
    cur.execute("SELECT setting::int FROM pg_settings WHERE name = 'tcp_user_timeout'")
    ((after,),) = cur.fetchall()
    conn.close()
    assert after == 1000 * (values["idle"] + values["interval"] * values["count"]) == 60_000
