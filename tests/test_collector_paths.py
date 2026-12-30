"""The paths of the collector (docs/decisions/0014): a span of OpenTelemetry for each batch that is written, and one for each
rare thing. All job numbers, hosts, sites and users here are made up."""

from __future__ import annotations

import contextlib
import os
import re
import subprocess
import time

import collector_rig
import counts_rig
import pytest
import receiver
import rig
from collector_rig import Change
from test_collector_days import old_and_young
from test_collector_job_info import ON as WITH_JOB_INFO
from test_collector_job_info import RAN, gone, jobs, life, wait_jobs
from test_paths import ALWAYS, KEYS, loaded, on, threads

BATCH = "write TaskQueue_Jobs_ALICE"
CONSUMER = 5  # OTLP's number of the span kind
LOCKED = "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'"


def start(image, db, work, to, name: str = "collector", faster: float = 1, options=(), env: dict | None = None, **more) -> collector_rig.Collector:
    """Up, with paths to this receiver or endpoint; None: without paths."""
    variables = {"SILENCE_SECONDS": "86400", **(env or {}), **({} if to is None else on(to, **more))}
    collector = collector_rig.Collector(image, db, work, name, env=variables, faster=faster, options=options)
    collector.wait_up(db)
    # And its first turn is over: while it still attaches today's and tomorrow's partitions, a test that takes the table (held)
    # would have it wait for that, and not in the write of the first change.
    rig.wait_for(lambda: db.rows("SELECT count(*) FROM pg_inherits WHERE inhparent = 'job_status_changes'::regclass")[0][0] >= 2, 15, 0.05)
    return collector


def named(collector: receiver.Receiver, name: str) -> list[receiver.Span]:
    return [s for s in collector.spans() if s.name == name]


def wait_span(collector: receiver.Receiver, name: str, seconds: float = 30, where=lambda s: True) -> receiver.Span:
    return rig.wait_for(lambda: [s for s in named(collector, name) if where(s)], seconds, every=0.2)[0]


@contextlib.contextmanager
def held(db, table: str = "job_status_changes"):
    """Somebody has the table, so that nobody writes into it."""
    lock = db.connect()
    lock.autocommit = False
    lock.cursor().execute(f"LOCK TABLE {table} IN EXCLUSIVE MODE")
    try:
        yield
    finally:
        lock.rollback()
        lock.close()


def nothing_of_them(collector: receiver.Receiver, *words: str) -> None:
    """Whatever has arrived: only what is on the list, under the collector's name, and none of these words."""
    spans = collector.spans()
    assert spans and {k for s in spans for k in s.attributes} <= KEYS
    assert "alice.job.id" not in {k for s in spans for k in s.attributes}
    for resource in collector.resources():
        assert set(resource) <= {"service.name", "service.instance.id", "telemetry.sdk.language", "telemetry.sdk.name", "telemetry.sdk.version"}
        assert resource["service.name"] == "jobs-collector"
    everything = b"".join(collector.bodies)
    for word in (".example", "mon_user", "exception.message", "exception.stacktrace", *words):
        assert word.encode() not in everything, word


@pytest.mark.parametrize("paths", ["off", "on"])
def test_collector_paths_without_an_endpoint_nothing_of_opentelemetry_is_loaded_or_started(image, empty, tmp_path, paths):
    classes = tmp_path / "classes.log"
    nowhere = f"http://127.0.0.1:{rig.free_port()}"
    # without an endpoint the other variables change nothing
    otel = on(nowhere) if paths == "on" else {"OTEL_TRACES_SAMPLER": ALWAYS, "OTEL_SERVICE_NAME": "a name"}
    collector = start(image, empty, tmp_path, None, env=otel, options=[f"-Xlog:class+load=info:file={classes}"])
    collector.tell([Change(7_000_001, 15, collector_rig.now_ms())])
    rig.wait_for(lambda: collector.metrics()["rows_written_total"] == 1, 10)
    names, metrics = threads(collector), collector.metrics()
    collector.kill()
    of_them = {name for name in loaded(classes) if name.startswith(("io.opentelemetry", "OtelSpans"))}
    theirs = [name for name in names if re.match("BatchSpan|HttpClient|jdkhttp", name)]
    if paths == "on":
        assert of_them and theirs, "the test can see them"
        assert "path_spans_total" in metrics
    else:
        assert not of_them and not theirs
        assert "paths" not in collector.log.read_text()
        assert not [name for name in metrics if "path" in name]


def test_collector_paths_a_batch_has_a_span_of_the_work_with_its_counts_and_how_long_it_had_waited(image, empty, tmp_path):
    to = receiver.Receiver()
    names_of = {"OTEL_INSTRUMENTATION_COMMON_PEER_SERVICE_MAPPING": "127.0.0.1=the-database,monalisa.cern.ch=the-stream"}
    collector = start(image, empty, tmp_path, to, **names_of)
    changes = collector_rig.lives(20)
    with held(empty):
        collector.tell(changes[:1])  # the writer takes it, and waits for the table
        rig.wait_for(lambda: empty.rows(LOCKED)[0][0] == 1, 15, 0.05)
        collector.tell(changes[1:])  # these wait in the queue
        rig.wait_for(lambda: collector.total("changes_total") == len(changes), 10)
        time.sleep(2)
    collector_rig.wait_rows(empty, changes, 10)
    collector.tell(changes)  # again: their rows are there
    rig.wait_for(lambda: collector.metrics()["rows_repeated_total"] == len(changes), 10)

    def all_told():
        batches = named(to, BATCH)
        return sum(s.attributes["messaging.batch.message_count"] for s in batches) == 2 * len(changes) and to.spans()

    spans = rig.wait_for(all_told, 30, every=0.2)
    assert collector.metrics()['path_spans_exported_total{result="sent"}'] > 0
    collector.kill()
    batches = sorted((s for s in spans if s.name == BATCH), key=lambda s: s.start_ns)
    first, second = batches[0], batches[1]
    assert first.attributes["messaging.batch.message_count"] == 1 and first.seconds > 1.5, "the work of this one took long"
    assert second.attributes["messaging.batch.message_count"] == len(changes) - 1
    assert second.attributes["alice.changes.oldest_waited_seconds"] > 1.5 > second.seconds, "that one waited, which is no length"
    for batch in batches:
        about = batch.attributes
        assert batch.parent == b"" and batch.kind == CONSUMER and batch.status != receiver.ERROR
        assert [about[k] for k in ("messaging.system.name", "messaging.operation.name", "messaging.operation.type", "messaging.destination.name")] == [
            "monalisa", "write", "process", "TaskQueue_Jobs_ALICE",
        ]  # fmt: skip
        assert about["peer.service"] == "the-stream"
        assert about["alice.changes.waiting"] >= about["messaging.batch.message_count"]
        assert about["alice.changes.oldest_age_seconds"] >= about["alice.changes.newest_age_seconds"] >= 0
        assert about["alice.changes.oldest_waited_seconds"] >= about["alice.changes.newest_waited_seconds"] >= 0
        assert about["alice.write.rows"] + about["alice.write.repeated"] == about["messaging.batch.message_count"]
        assert about["alice.write.refused"] == 0 and "alice.job_info.rows" not in about
        statement = [s for s in spans if s.parent == batch.id]
        assert [s.name for s in statement] == ["database write"]
        assert [statement[0].attributes[k] for k in ("db.system.name", "db.namespace", "db.collection.name", "peer.service", "alice.write.rows")] == [
            "postgresql", empty.name, "job_status_changes", "the-database", about["alice.write.rows"],
        ]  # fmt: skip
        assert batch.start_ns <= statement[0].start_ns <= statement[0].end_ns <= batch.end_ns
    assert sum(s.attributes["alice.write.rows"] for s in batches) == len(changes) == sum(s.attributes["alice.write.repeated"] for s in batches)
    nothing_of_them(to)


def test_collector_paths_of_the_last_writes_are_sent_when_it_ends(image, empty, tmp_path):
    to = receiver.Receiver()
    collector = start(image, empty, tmp_path, to, OTEL_BSP_SCHEDULE_DELAY="60000")  # only the end sends them
    changes = collector_rig.lives(100)
    with held(empty):
        collector.tell(changes)
        rig.wait_for(lambda: collector.total("changes_total") == len(changes), 10)
        collector.process.terminate()
        time.sleep(1)
        assert not to.bodies
    assert collector.process.wait(20) == 0
    assert collector_rig.rows(empty) == {c.row() for c in changes}
    assert sum(s.attributes["messaging.batch.message_count"] for s in named(to, BATCH)) == len(changes)


def test_collector_paths_a_receiver_that_will_not_take_them_costs_no_change_and_no_second_at_the_end(image, server, tmp_path):
    took = {}
    for mode in ("off", "away", "refuse", "slow", "hangup", "stall", "flood"):
        to = None if mode in ("off", "away") else receiver.Receiver(mode)
        endpoint = f"http://127.0.0.1:{rig.free_port()}" if mode == "away" else to and to.endpoint
        with server.database(tables=False) as db:
            collector = start(image, db, tmp_path, endpoint, mode, OTEL_BSP_EXPORT_TIMEOUT="500")
            changes = []
            for turn in range(8):  # while it exports, or tries to
                some = collector_rig.lives(100, first_job=7_000_000 + 1000 * turn)
                collector.tell(some)
                changes += some
                collector_rig.wait_rows(db, changes, 10)
                time.sleep(0.3)
            last = collector_rig.lives(2000, first_job=8_000_000)
            with held(db):
                collector.tell(last)
                rig.wait_for(lambda: collector.total("changes_total") == len(changes) + len(last), 30, 0.05)
                collector.process.terminate()
                time.sleep(1)
                assert collector.process.poll() is None, f"{mode}: it ends before it has written"
            began = time.monotonic()
            assert collector.process.wait(20) == 0, mode
            took[mode] = time.monotonic() - began
            assert collector_rig.rows(db) == {c.row() for c in changes + last}, mode
        log = collector.log.read_text()
        assert "everything received is written: ending" in log, mode
        assert not re.search(r"Exception: |^\s+at |SEVERE|WARNING", log, re.MULTILINE), (mode, log)
        if to:
            assert to.asked and not to.bodies, mode
            to.stop()
    rounded = {mode: round(seconds, 2) for mode, seconds in took.items()}
    print(f"\nfrom the table being free to the end, in s: {rounded}")
    assert all(seconds < took["off"] + 1 for seconds in took.values()), took


def test_collector_paths_a_database_that_is_away_and_what_is_written_again(image, server, empty, tmp_path):
    to = receiver.Receiver()
    collector = start(image, empty, tmp_path, to)
    changes = collector_rig.lives(10)
    collector.tell(changes)
    collector_rig.wait_rows(empty, changes, 10)
    server.stop()
    more = collector_rig.lives(10, first_job=8_000_000)
    collector.tell(more)
    failed = wait_span(to, BATCH, where=lambda s: s.status == receiver.ERROR)
    server._serve()
    empty._conn = None
    collector_rig.wait_rows(empty, changes + more, 30)
    again = wait_span(to, "write again")
    collector.kill()
    assert failed.failed == "org.postgresql.util.PSQLException" and failed.attributes["db.response.status_code"].startswith("08")
    assert failed.attributes["alice.changes.waiting"] == len(more) and failed.description.startswith("org.postgresql.util.PSQLException at ")
    # the database here does not wait for its log, so a row or all of them can have been lost with it: what writing again is for
    assert again.attributes["messaging.batch.message_count"] == len(changes) and 0 <= again.attributes["alice.write.rows"] <= len(changes)
    assert f"{again.attributes['alice.write.rows']} of their rows had been missing" in collector.log.read_text()
    assert [s for s in to.spans() if s.parent == again.id and s.name == "database write"]
    nothing_of_them(to, "Connection refused", "terminating connection")


def test_collector_paths_a_turn_that_fails_outside_a_batch_has_a_span_of_its_own(image, server, empty, tmp_path):
    """Nothing is heard: the look at the table's newest change fails, ten times faster every second."""
    to = receiver.Receiver()
    collector = start(image, empty, tmp_path, to, faster=10)
    server.stop()
    failed = wait_span(to, "write failed")
    server._serve()
    empty._conn = None
    collector.kill()
    assert failed.status == receiver.ERROR and failed.attributes["db.system.name"] == "postgresql"
    assert failed.attributes["db.response.status_code"].startswith("08") and failed.attributes["alice.changes.waiting"] == 0


def test_collector_paths_a_step_that_fails_after_a_batch_has_a_span_from_where_it_began(image, empty, tmp_path):
    """The batch is written, slowly, and the step after it fails: the look for old days, which here follows the first batch."""
    start(image, empty, tmp_path, None, "first").kill()  # it makes the table
    empty.execute(
        "CREATE FUNCTION slow_then_lost() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_sleep(1.5); "
        "PERFORM set_config('search_path', 'nowhere', false); RETURN NEW; END $$"
    )  # what comes next on the connection fails
    empty.execute("CREATE TRIGGER slow_then_lost BEFORE INSERT ON job_status_changes FOR EACH ROW EXECUTE FUNCTION slow_then_lost()")
    to = receiver.Receiver()
    lock = empty.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_status_changes IN ACCESS EXCLUSIVE MODE")  # nothing is read: the first turn waits
    collector = collector_rig.Collector(image, empty, tmp_path, env={"SILENCE_SECONDS": "86400", **on(to)})
    rig.wait_for(lambda: collector.status("healthz") == 200, 30, 0.05)
    collector.tell([Change(7_000_001, 15, collector_rig.now_ms())])
    rig.wait_for(lambda: collector.total("changes_total") == 1, 10, 0.05)
    lock.rollback()
    lock.close()
    failed = wait_span(to, "write failed")
    batch = wait_span(to, BATCH)
    collector.kill()
    assert failed.attributes["db.response.status_code"] == "42P01" and batch.seconds > 1.4
    assert failed.start_ns >= batch.end_ns and failed.seconds < 1, "not over what had ended well"


def test_collector_paths_a_row_that_the_database_refuses_is_an_error_and_its_log_line_has_no_row(image, empty, tmp_path):
    to = receiver.Receiver()
    collector = start(image, empty, tmp_path, to)
    empty.execute("ALTER TABLE job_status_changes ADD CONSTRAINT no CHECK (host <> 'secret-host.example')")
    now = collector_rig.now_ms()
    good, bad = Change(7_000_001, 15, now), Change(7_000_002, 15, now, "secret-host.example")
    collector.tell([good, bad])
    refused = wait_span(to, BATCH, where=lambda s: s.status == receiver.ERROR)
    rig.wait_for(lambda: collector.metrics()['changes_refused_total{reason="by_database"}'] == 1, 10)
    spans = to.spans()
    log = collector.log.read_text()
    collector.kill()
    assert refused.failed == "refused" and refused.attributes["alice.write.refused"] == 1
    statements = [s for s in spans if s.name == "database write" and s.status == receiver.ERROR]
    assert statements and all(s.attributes["db.response.status_code"] == "23514" for s in statements)
    assert "the database refuses a change of job 7000002" in log and "violates check constraint" in log
    assert "secret-host" not in log and "Failing row" not in log, "what the database quotes of the row"
    nothing_of_them(to, "secret-host", "Failing row")


def test_collector_paths_what_is_refused_dropped_or_of_a_user_is_told(image, empty, tmp_path):
    to = receiver.Receiver()
    # ten times faster: what is counted elsewhere is told every second
    collector = start(image, empty, tmp_path, to, faster=10, env={"MAX_CHANGES_IN_MEMORY": "1000"})
    now = collector_rig.now_ms()
    collector.send([
        Change(0, 15, now).line(),
        Change(7_000_001, 15, now - 30 * 86_400_000).line(),
        f"{now}\twn1.example\tcluster=Other\tjobID=1\tstatusID=15",
        f"{now}\tsomebody_made_up\tcluster=ALICE_Users_Jobs_Summary\tRUNNING_jobs=1",
    ])  # fmt: skip
    for reason in ("malformed", "too_old", "other_cluster"):
        wait_span(to, "changes refused", where=lambda s: s.attributes["alice.refused.reason"] == reason)
    user = wait_span(to, "counts refused", where=lambda s: s.attributes["alice.refused.reason"] == "user")
    changes = collector_rig.lives(500)
    with held(empty):
        collector.tell(changes)
        rig.wait_for(lambda: collector.metrics()["changes_dropped_total"] == len(changes) - 1000, 10)
    dropped = wait_span(to, "changes dropped")
    collector.kill()
    by_reason = {s.attributes["alice.refused.reason"]: s for s in named(to, "changes refused")}
    assert [s.attributes["alice.refused.count"] for s in by_reason.values()] == [1, 1, 1]
    assert {reason: s.failed for reason, s in by_reason.items()} == {"malformed": "refused", "too_old": "refused", "other_cluster": None}
    assert user.failed == "refused" and user.attributes["alice.refused.count"] == 1
    assert dropped.failed == "dropped" and dropped.attributes["alice.changes.dropped"] == len(changes) - 1000
    assert all(s.parent == b"" for s in [*by_reason.values(), user, dropped])
    nothing_of_them(to, "somebody_made_up", "Other")


def test_collector_paths_a_past_a_gap_and_what_is_lost_are_told(image, empty, tmp_path):
    to = receiver.Receiver()
    collector = start(image, empty, tmp_path, to, faster=10)
    now = collector_rig.now_ms()
    collector.tell([Change(6_000_000, 7, now - 60_000)])
    rig.wait_for(lambda: collector.metrics()["rows_written_total"] == 1, 10)
    begin = now - 30_000  # 30 s after the newest change there was
    collector.send(half for i in range(5) for half in Change(7_000_000 + i, 7, begin + i).halves())
    past = wait_span(to, "join the past")
    gap = wait_span(to, "gap")
    lost = wait_span(to, "changes lost")
    collector.kill()
    assert past.status != receiver.ERROR and [past.attributes[k] for k in ("alice.past.joined", "alice.past.ambiguous")] == [4, 1]
    assert gap.failed == "gap" and abs(gap.attributes["alice.gap.seconds"] - 30) < 0.1
    assert lost.failed == "unresolved" and lost.attributes["alice.changes.lost"] == 1
    nothing_of_them(to)


def test_collector_paths_a_silence_that_asks_for_another_proxy_is_told(image, empty, tmp_path):
    to = receiver.Receiver()
    collector = start(image, empty, tmp_path, to, faster=10, env={"SILENCE_SECONDS": "10"})
    collector.tell([Change(6_000_000, 7, collector_rig.now_ms())])
    rig.wait_for(lambda: collector.metrics()["rows_written_total"] == 1, 10)
    empty.execute("INSERT INTO job_status_changes (job_id, status_id, status, status_time) VALUES (1, 7, 'STARTED', now() + interval '1 minute')")
    asked = wait_span(to, "ask for another proxy")
    collector.kill()
    assert asked.failed == "silence" and asked.attributes["alice.silence.deaf"] is True, "while the table has newer changes"
    assert asked.attributes["alice.silence.seconds"] >= 1
    nothing_of_them(to)


def test_collector_paths_the_counts_that_are_written_and_why_they_are_not(image, empty, tmp_path):
    to = receiver.Receiver()
    collector = counts_rig.start(image, empty, tmp_path, faster=30, **on(to))
    collector.send(s.line() for s in [counts_rig.Count(counts_rig.then(1), "Made_Up")])
    written = wait_span(to, "write counts", where=lambda s: s.attributes.get("alice.write.rows", 0) > 0)
    empty.execute("REVOKE INSERT ON job_counts FROM mon_user")
    collector.send(s.line() for s in [counts_rig.Count(counts_rig.then(2), "Made_Up")])
    failed = wait_span(to, "write counts", where=lambda s: s.status == receiver.ERROR)
    collector.kill()
    assert written.status != receiver.ERROR and written.attributes["db.collection.name"] == "job_counts"
    assert failed.failed == "org.postgresql.util.PSQLException" and failed.attributes["db.response.status_code"] == "42501"
    nothing_of_them(to, "Made_Up", "permission denied")


def test_collector_paths_partitions_that_are_dropped_are_told(image, empty, tmp_path):
    old_and_young(image, empty, tmp_path)
    to = receiver.Receiver()
    collector = start(image, empty, tmp_path, to)
    dropped = wait_span(to, "drop old partitions")
    collector.kill()
    assert dropped.attributes["alice.partitions.dropped"] == 2 and dropped.status != receiver.ERROR
    assert dropped.attributes["db.collection.name"] == "job_status_changes" and len(named(to, "drop old partitions")) == 1


def test_collector_paths_job_info_that_cannot_be_written_is_an_error_of_the_batch_and_what_is_owed_has_its_own(image, switched, tmp_path):
    to = receiver.Receiver()
    collector = start(image, switched, tmp_path, to, env=WITH_JOB_INFO)
    with gone(switched):
        collector.tell(life(1, *RAN))
        failed = wait_span(to, BATCH, where=lambda s: s.status == receiver.ERROR)
    owed = wait_span(to, "write owed job_info", where=lambda s: s.attributes.get("alice.job_info.rows") == 1)
    rig.wait_for(lambda: jobs(switched) == {1}, 30)
    collector.tell(life(2, *RAN))
    later = wait_span(to, BATCH, where=lambda s: s.attributes.get("alice.job_info.rows") == 1)
    collector.kill()
    assert failed.failed == "job_info_failed" and failed.attributes["db.response.status_code"] == "42P01"
    assert failed.attributes["alice.job_info.owed"] == 1 and failed.attributes["alice.write.rows"] == len(RAN), "the changes went on"
    assert owed.attributes["db.collection.name"] == "job_info" and owed.attributes["alice.job_info.owed"] == 0
    assert later.status != receiver.ERROR and later.attributes["alice.job_info.owed"] == 0
    nothing_of_them(to, "does not exist")


@pytest.mark.parametrize("receiving", [True, False], ids=["taken", "not taken"])
def test_collector_paths_go_out_and_stay_quiet_after_what_the_library_does(image, tmp_path, receiving):
    """MonALISA's library reads its settings file into the logging, at first use and whenever the file changes, which forgets
    every level set before; what OpenTelemetry would log then quotes its exceptions. And it installs a security manager."""
    to = receiver.Receiver()
    endpoint = to.endpoint if receiving else f"http://127.0.0.1:{rig.free_port()}"
    env = {
        **os.environ,
        **on(endpoint),
        "STATE_DIR": str(tmp_path),
        "POSTGRES_HOST": "127.0.0.1",
        "POSTGRES_PORT": "1",
        "POSTGRES_DB": "x",
        "POSTGRES_USER": "x",
        "POSTGRES_PASSWORD": "x",
    }
    options = ["-Djava.security.policy=conf/policy.all"]
    process = image.java("CollectorLogging", options=options, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    said, _ = process.communicate(timeout=90)
    assert process.returncode == 0, said
    assert "paths are on" in said and "the settings were read again" in said, said
    if receiving:
        assert "sent 1, failed 0" in said and [s.name for s in to.spans()] == ["made up"], said
    else:
        assert "sent 0, failed 1" in said and "the receiver does not take the paths" in said, said
    assert not re.search(r"Failed to export|SEVERE|WARNING", said), said  # what its own logging would say


def run_now(node: str, job: int) -> Change:
    return Change(job, 10, collector_rig.now_ms(), node)


@contextlib.contextmanager
def refusing_job_info(db, job: int, code: str = "P0001"):
    """job_info cannot be written for this job, with a code of its own."""
    db.execute(f"CREATE FUNCTION no_info() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE 'no' USING ERRCODE = '{code}'; END $$")
    db.execute(f"CREATE TRIGGER no_info BEFORE INSERT ON job_info FOR EACH ROW WHEN (NEW.job_id = {job}) EXECUTE FUNCTION no_info()")
    try:
        yield
    finally:
        db.execute("DROP TRIGGER no_info ON job_info; DROP FUNCTION no_info()")


def in_one_batch(collector, db, changes) -> None:
    """Told so that the writer takes them all at once: after one of a job that has not run, while it writes that one."""
    with held(db):
        collector.tell([Change(1_000_000, 5, collector_rig.now_ms(), "NO_SITE")])
        rig.wait_for(lambda: db.rows(LOCKED)[0][0] == 1, 15, 0.05)
        before = collector.total("changes_total")
        collector.tell(changes)
        rig.wait_for(lambda: collector.total("changes_total") == before + len(changes), 10, 0.05)


def test_collector_paths_a_failure_of_job_info_while_writing_again_is_told_there(image, switched, tmp_path):
    to = receiver.Receiver()
    collector = start(image, switched, tmp_path, to, env=WITH_JOB_INFO)
    collector.tell(life(1, *RAN))
    wait_jobs(switched, {1})
    with gone(switched):
        switched.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE application_name = 'jobs-collector'")
        again = wait_span(to, "write again")
    collector.tell(life(2, *RAN))
    later = wait_span(to, BATCH, where=lambda s: s.start_ns > again.end_ns)
    collector.kill()
    assert again.failed == "job_info_failed" and again.attributes["db.response.status_code"] == "42P01"
    assert later.status != receiver.ERROR, "it was not this batch's"


def test_collector_paths_a_batch_that_fails_halfway_takes_no_failure_of_job_info_along(image, switched, tmp_path):
    """One row is refused, so the batch is halved: the first half is written without job_info, the second fails."""
    to = receiver.Receiver()
    collector = start(image, switched, tmp_path, to, env=WITH_JOB_INFO)
    switched.execute("ALTER TABLE job_status_changes ADD CONSTRAINT no CHECK (host <> 'secret-host.example')")
    switched.execute("CREATE FUNCTION lost() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE 'lost' USING ERRCODE = 'XX000'; END $$")
    switched.execute("CREATE TRIGGER lost BEFORE INSERT ON job_status_changes FOR EACH ROW WHEN (NEW.job_id = 3) EXECUTE FUNCTION lost()")
    with refusing_job_info(switched, 1):
        changes = [run_now("wn1.example", 1), run_now("secret-host.example", 2), run_now("wn1.example", 3)]
        in_one_batch(collector, switched, changes)
        failed = wait_span(to, BATCH, where=lambda s: s.status == receiver.ERROR)
        switched.execute("DROP TRIGGER lost ON job_status_changes")
        rig.wait_for(lambda: 3 in {job for (job,) in switched.rows("SELECT job_id FROM job_status_changes")}, 30)
        rig.wait_for(lambda: [s for s in named(to, BATCH) if s.failed == "refused"], 30, every=0.2)
    collector.kill()
    assert failed.attributes["db.response.status_code"] == "XX000"
    assert named(to, "write again"), "the first half is written again"
    told = [s for s in to.spans() if s.name in (BATCH, "write again")]
    assert not [(s.name, s.failed) for s in told if s.attributes.get("db.response.status_code") == "P0001"], "job_info's failure was of the failed batch"


def test_collector_paths_a_failure_of_job_info_is_forgotten_once_it_is_written_again(image, switched):
    """Whatever has not been told of it by then: no later span is."""
    process = image.java(
        "CollectorJobInfoForgets", switched.server.port, switched.name, options=["-Dfetcher.faster=100"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True
    )
    said, _ = process.communicate(timeout=60)
    assert process.returncode == 0, said


def test_collector_paths_a_batch_with_a_refused_row_and_a_failure_of_job_info_says_one_of_them_whole(image, switched, tmp_path):
    """The error and the database's code are of the same thing: job_info's, as the refused rows are counted beside."""
    to = receiver.Receiver()
    collector = start(image, switched, tmp_path, to, env=WITH_JOB_INFO)
    switched.execute("ALTER TABLE job_status_changes ADD CONSTRAINT no CHECK (host <> 'secret-host.example')")
    with refusing_job_info(switched, 1):
        in_one_batch(collector, switched, [run_now("wn1.example", 1), run_now("secret-host.example", 2)])
        failed = wait_span(to, BATCH, where=lambda s: s.status == receiver.ERROR)
    collector.kill()
    assert [failed.failed, failed.attributes["db.response.status_code"], failed.attributes["alice.write.refused"]] == ["job_info_failed", "P0001", 1]
