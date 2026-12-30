"""The paths of the fetcher (docs/decisions/0014): spans of OpenTelemetry for a question to CERN and what comes of it."""

from __future__ import annotations

import contextlib
import os
import re
import socket
import subprocess
import time
from pathlib import Path

import pytest
import receiver
import rig
import world
from test_reruns import JOB, record
from test_text import dictionary, ran

#: the only attributes a span may have, as the fetcher's own list says them; tests/fast/test_spans.py holds that list
KEYS = set(re.findall(r'\w+\("([^"]+)"\)', re.search(r"enum Key \{(.*?);\n", (rig.REPO / "src/Spans.java").read_text(), re.DOTALL)[1]))
ALWAYS = "parentbased_always_on"


def on(to, sampler: str = ALWAYS, **more) -> dict[str, str]:
    """The variables that turn paths on, towards a receiver or an endpoint."""
    endpoint = to if isinstance(to, str) else to.endpoint
    return {"OTEL_EXPORTER_OTLP_ENDPOINT": endpoint, "OTEL_TRACES_SAMPLER": sampler, "OTEL_BSP_SCHEDULE_DELAY": "200", **more}


def complete(landing) -> int:
    return landing.rows("SELECT count(*) FROM job_info WHERE jdl_set AND trace_set AND status IS NOT NULL")[0][0]


def jobs_of(n: int) -> list[world.Job]:
    return world.make(n, time.time() - 3600, 1, (10, 20), troubles={})


def threads(fetcher) -> list[str]:
    """Their names, as the kernel has them: the first 15 characters."""
    return [p.read_text().strip() for p in Path(f"/proc/{fetcher.process.pid}/task").glob("*/comm")]


def loaded(log: Path) -> set[str]:
    return {line.split("[class,load]")[1].split()[0] for line in log.read_text().splitlines() if "[class,load]" in line}


@pytest.mark.parametrize("paths", ["off", "on"])
def test_without_an_endpoint_nothing_of_opentelemetry_is_loaded_or_started(image, key, landing, tmp_path, paths):
    jobs = jobs_of(5)
    record(landing, *[j.id for j in jobs], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    classes = tmp_path / "classes.log"
    nowhere = f"http://127.0.0.1:{rig.free_port()}"
    # without an endpoint the other variables change nothing
    otel = on(nowhere) if paths == "on" else {"OTEL_TRACES_SAMPLER": ALWAYS, "OTEL_SERVICE_NAME": "a name"}
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 100, 4, 30, [f"-Xlog:class+load=info:file={classes}"], otel=otel)
    rig.wait_for(lambda: complete(landing) == 5, 60)
    names, metrics = threads(fetcher), fetcher.metrics()
    fetcher.kill()
    of_them = {name for name in loaded(classes) if name.startswith(("io.opentelemetry", "OtelSpans"))}
    theirs = [name for name in names if re.match("BatchSpan|HttpClient|jdkhttp", name)]
    if paths == "on":
        assert of_them and theirs, "the test can see them"
    else:
        assert not of_them and not theirs
        assert "paths" not in fetcher.log.read_text() and "trace_id=" not in fetcher.log.read_text()
        assert not [name for name in metrics if "path" in name]


def cases(image, name, *args, options=(), env=None) -> str:
    """One case of tests/java/PathsCases.java, in a program of its own. @return what it has said"""
    process = image.java("PathsCases", name, *args, options=options, env={**os.environ, **(env or {})}, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    said, _ = process.communicate(timeout=120)
    assert process.returncode == 0, said
    return said


def test_a_memory_that_is_full_in_the_paths_turns_them_off_and_nothing_else(image):
    said = cases(image, "aMemoryThatIsFullInThePaths", options=["-Xmx64m"], env=on(receiver.Receiver()))
    assert said.count("paths are off") == 1, said


def against(landing, tmp_path, image, name, job: int, options=()) -> str:
    """A case that writes into the test's database, about one job that lacks everything."""
    record(landing, job, ago="7 min")
    return cases(image, name, landing.server.port, landing.name, tmp_path, job, options=options)


def test_of_two_answers_about_one_job_in_one_write_each_has_its_own_path(image, landing, tmp_path):
    landing.execute(f"ALTER TABLE mon_jdls ADD CONSTRAINT no CHECK (job_id <> {JOB})")
    against(landing, tmp_path, image, "twoAnswersAboutOneJobInOneWrite", JOB)


@pytest.mark.parametrize("name", ["aWriteThatSucceedsAtTheSecondTry", "aWriteThatIsNoLongerAllowed"])
def test_a_write_is_an_error_only_for_what_is_thrown(image, landing, tmp_path, name):
    against(landing, tmp_path, image, name, JOB)


def test_an_answer_that_is_dropped_before_its_write_has_no_span_of_one(image, landing, tmp_path):
    against(landing, tmp_path, image, "aDroppedAnswerIsNotWritten", JOB)


def test_a_refused_status_is_counted_also_where_the_lease_ends_before_the_next(image, landing, tmp_path):
    record(landing, JOB, JOB + 1, ago="7 min")
    landing.execute("CREATE FUNCTION no() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_sleep(3); RAISE 'no' USING ERRCODE = '23514'; END $$")
    landing.execute(f"CREATE TRIGGER no BEFORE UPDATE ON job_info FOR EACH ROW WHEN (OLD.job_id = {JOB}) EXECUTE FUNCTION no()")
    cases(image, "aRefusalBeforeTheLeaseEndsIsCounted", landing.server.port, landing.name, tmp_path, JOB)


def test_a_course_that_cannot_be_read_is_an_error_of_the_reading(image):
    cases(image, "aCourseThatCannotBeReadIsAnErrorOfTheReading")


def test_a_trace_that_replaces_nothing_misses_nothing(image, landing, tmp_path):
    record(landing, JOB, ago="7 min")
    landing.execute("INSERT INTO trace (job_id, lastStatusChangeTimestamp) VALUES (%s, 99999999999999)", (JOB,))
    landing.execute("REVOKE INSERT, UPDATE, DELETE ON trace_usage FROM mon_user")
    cases(image, "aTraceThatReplacesNothingMissesNothing", landing.server.port, landing.name, tmp_path, JOB)


def test_a_question_about_a_job_read_again_and_a_new_one_says_so(image, key, landing, tmp_path):
    jobs = jobs_of(2)
    again, fresh = jobs[0].id, jobs[1].id
    record(landing, fresh, ago="7 min")  # not of the backlog: first in the question
    record(landing, again, ago="20 min")
    landing.execute("UPDATE job_info SET jdl_set = true, trace_set = true, status = 'DONE', trace_read_at = now() - interval '1 hour' WHERE job_id = %s", (again,))
    stub = rig.Stub(image, key, jobs, tmp_path)
    collector = receiver.Receiver()
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 100, 4, 30, otel=on(collector))

    def asked_together():
        return [s for s in collector.spans() if s.name == "question status" and sorted(s.attributes.get("alice.job.ids", [])) == sorted([again, fresh])]

    found = rig.wait_for(asked_together, 60, every=0.5)
    fetcher.kill()
    assert found[0].attributes["alice.question.reread"] is True


def test_a_trace_too_large_to_read_is_an_error_of_the_call(image, key, landing, tmp_path):
    jobs = jobs_of(30)
    huge = jobs[10].id
    record(landing, *[j.id for j in jobs], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    stub.tell(f"huge {huge}")
    collector = receiver.Receiver()
    # time only ten times as fast: an answer has 6 s, and this one takes more than 1 to come
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 100, 4, 10, ["-Xmx60m"], otel=on(collector))

    def calls():
        paths = [p for p in receiver.questions(collector.spans(), huge) if p[0].name == "question trace"]
        return [s for p in paths for s in p if s.name == "GetTraceLog"]

    found = rig.wait_for(calls, 60, every=0.5)
    log = fetcher.log.read_text()
    fetcher.kill()
    assert "OutOfMemoryError" in log, "it was the memory, not the time"
    assert found[0].failed == "java.lang.OutOfMemoryError", (found[0], log)


def test_nothing_is_built_below_a_path_that_is_not_recorded(image):
    cases(image, "belowARootThatIsNotRecordedNothingIsAsked")
    cases(image, "aPathThatIsNotChosenIsNotRecorded", env=on(receiver.Receiver(), "always_off"))


def test_a_thread_of_the_paths_that_dies_does_not_end_the_program_and_turns_them_off(image):
    collector = receiver.Receiver()
    process = image.java("PathsThreads", env={**os.environ, **on(collector)}, stdout=subprocess.PIPE, text=True)
    said, _ = process.communicate(timeout=60)
    assert process.returncode == 0, said
    assert {re.match("survived ([A-Za-z]+)", line)[1] for line in said.splitlines() if line.startswith("survived")} >= {"BatchSpanProcessor", "HttpClient", "jdkhttp"}, said
    assert said.count("paths are off") == 1, said


#: the spans of an ordinary question, its root first; "connect" comes on top where a connection is new
ORDINARY = {
    "question jdl": ["wait for the brake", "GetJDL", "read the answer", "wait for the writer", "write"],
    "question status": ["wait for the brake", "GetPS", "read the answer", "wait for the writer", "write"],
    "question trace": ["wait for the brake", "GetTraceLog", "read the answer", "wait for a text thread", "mask and pack the text", "wait for the writer", "write"],
}


def whole(path: list[receiver.Span]) -> bool:
    return any(span.name == "write" for span in path)


def ordinary(path: list[receiver.Span]) -> list[str]:
    return sorted(span.name for span in path[1:] if span.name != "connect")


def test_each_question_has_its_path_and_nothing_of_a_text_a_job_or_a_user_is_in_it(image, key, landing, tmp_path):
    jobs = jobs_of(12)
    record(landing, *[j.id for j in jobs], ago="7 min")
    dictionary(landing)
    stub = rig.Stub(image, key, jobs, tmp_path)
    collector = receiver.Receiver()
    # the names by address, as OpenTelemetry's Java agent takes them; what is no pair is passed over
    names_of = {"OTEL_INSTRUMENTATION_COMMON_PEER_SERVICE_MAPPING": "elsewhere=x, 127.0.0.1 = the-other-side ,nonsense,=y,z="}
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 100, 4, 30, otel=on(collector, **names_of))
    rig.wait_for(lambda: complete(landing) == len(jobs), 60)

    def arrived():
        spans = collector.spans()
        found = all({p[0].name for p in receiver.questions(spans, j.id) if whole(p)} >= {"question jdl", "question status", "question trace"} for j in jobs)
        return found and [s for s in spans if s.name == "database write"] and spans

    spans = rig.wait_for(arrived, 30, every=0.5)
    fetcher.kill()

    for job in jobs:
        mine = receiver.questions(spans, job.id)
        path = next(p for p in mine if p[0].name == "question trace")
        root, names = path[0], [s.name for s in path]
        for other in mine:
            if whole(other):
                assert ordinary(other) == sorted(ORDINARY[other[0].name]), [s.name for s in other]
        assert [root.attributes.get(k) for k in ("alice.question.kind", "alice.question.jobs", "alice.job.id", "alice.question.attempt")] == ["trace", 1, job.id, 1]
        assert root.attributes["alice.question.result"] == "ok" and root.attributes["alice.computing_element"] == "ALICE::Made-Up::ARC"
        assert root.parent == b"" and all(s.parent == root.id for s in path[1:] if s.name != "connect"), names
        assert all(root.start_ns <= s.start_ns <= s.end_ns <= root.end_ns for s in path), "a path is one question: its root covers its parts"
        # one clock for a path: what was cut at one instant has that instant
        part = {s.name: s for s in path}
        assert part["wait for the brake"].end_ns == part["GetTraceLog"].start_ns and part["wait for the writer"].end_ns == part["write"].start_ns
        asked = next(s for s in path if s.name == "GetTraceLog")
        assert asked.attributes["rpc.system.name"] == "jalien" and asked.attributes["rpc.method"] == "GetTraceLog"
        assert asked.attributes["server.address"] == "127.0.0.1" and asked.attributes["server.port"] == stub.port
        assert asked.attributes["alice.answer.bytes"] > len(job.trace) / 2
        made = next(s for s in path if s.name == "mask and pack the text")
        assert made.attributes["alice.text.dictionary"] == 1 and 0 < made.attributes["alice.text.packed_bytes"] < made.attributes["alice.text.plain_bytes"]
        status = next(p for p in mine if p[0].name == "question status")[0]
        assert job.id in status.attributes.get("alice.job.ids", [status.attributes.get("alice.job.id")])

    # one write takes many answers: a span of its own, linked to their questions
    writes = [s for s in spans if s.name == "write answers"]
    linked = {link for s in writes for link in s.links}
    assert all((p[0].trace, p[0].id) in linked for job in jobs for p in receiver.questions(spans, job.id) if whole(p))
    assert all(s.parent == b"" and s.attributes["alice.write.answers"] == len(s.links) for s in writes)
    statements = [s for s in spans if s.name == "database write"]
    assert {s.parent for s in statements} <= {w.id for w in writes}
    assert {s.attributes["db.collection.name"] for s in statements} >= {"job_info", "mon_jdls", "trace"}
    assert all(s.attributes["db.system.name"] == "postgresql" for s in statements)
    # whom each call talks to: for the map of services
    calls = [s for s in spans if s.name in ("GetJDL", "GetPS", "GetTraceLog", "connect", "database write") or s.name.startswith("look ")]
    assert {s.attributes.get("peer.service") for s in calls} == {"the-other-side"}
    assert {s.attributes.get("db.namespace") for s in calls if "db.system.name" in s.attributes} == {landing.name}
    assert not [s.name for s in spans if s not in calls and "peer.service" in s.attributes]
    assert sum(s.attributes["alice.write.rows"] for s in statements if s.attributes["db.collection.name"] == "trace") == len(jobs)
    # a look at the database says how many it found
    assert any(s.name == "look jdl" and s.attributes["alice.look.jobs"] == len(jobs) for s in spans)

    assert not [s for s in spans if s.status == receiver.ERROR]
    assert not [s.name for s in spans if s.end_ns < s.start_ns]
    assert {k for s in spans for k in s.attributes} <= KEYS
    for resource in collector.resources():
        # the SDK's own: a random number for this run of the program, and what it is itself
        assert set(resource) <= {"service.name", "service.instance.id", "telemetry.sdk.language", "telemetry.sdk.name", "telemetry.sdk.version"}
        assert resource["service.name"] == "job-details-fetcher"
    everything = b"".join(collector.bodies)
    for word in (
        "aliprod", "/alice/", "o2.sh", "pythia8", "Job inserted", "db.example", ".site.example", "Job state", "JobAgent", "Pinning", "mon_user", "exception.message",
        "exception.stacktrace", rig.PASSPHRASE, str(tmp_path), socket.gethostname(),
    ):  # fmt: skip
        assert word.encode() not in everything, word


def test_a_question_that_fails_is_an_error_by_its_sort_and_without_its_message(image, key, landing, tmp_path):
    jobs = jobs_of(4)
    record(landing, *[j.id for j in jobs], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    stub.tell("errors 1")
    collector = receiver.Receiver()
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 100, 4, 30, otel=on(collector))
    rig.wait_for(lambda: any(p[0].attributes["alice.question.attempt"] > 1 for p in receiver.questions(collector.spans(), jobs[0].id)), 90, every=0.5)
    spans = collector.spans()
    log = fetcher.log.read_text()
    fetcher.kill()
    failed = [p for p in receiver.paths(spans).values() if p[0].name.startswith("question ") and p[0].status == receiver.ERROR]
    assert failed
    for path in failed:
        assert path[0].failed == "alien.api.ServerException" and path[0].description.startswith("alien.api.ServerException")
        assert path[0].attributes["alice.question.result"] == "failed"
        asked = next(s for s in path if s.name.startswith("Get"))
        assert asked.failed == "alien.api.ServerException"
    assert b"made up" not in b"".join(collector.bodies), "what CERN has said"
    # every line of the log about a job ends with the ids of its path
    lines = re.findall(r"^.* (?:jdl|status|trace) of \d+.*$", log, re.MULTILINE)
    assert lines and "made up" not in log
    ids = {(s.trace.hex(), s.id.hex()) for s in spans}
    found = [re.search(r" trace_id=([0-9a-f]{32}) span_id=([0-9a-f]{16})$", line) for line in lines]
    assert all(found), lines
    assert any(one.groups() in ids for one in found)


def test_where_no_path_is_recorded_the_log_has_no_ids(image, key, landing, tmp_path):
    jobs = jobs_of(2)
    record(landing, *[j.id for j in jobs], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    stub.tell("errors 1")
    collector = receiver.Receiver()
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 100, 4, 30, otel=on(collector, "always_off"))
    rig.wait_for(lambda: re.search(r" of \d+", fetcher.log.read_text()), 60)
    time.sleep(1)
    fetcher.kill()
    assert "trace_id=" not in fetcher.log.read_text() and not collector.bodies


def test_a_job_that_is_given_up_has_an_error_on_the_question_that_gave_it_up(image, key, landing, tmp_path):
    jobs = world.make(150, time.time() - 3600, 1, (10, 20), troubles={0: "no jdl"})
    record(landing, *[j.id for j in jobs[:5]], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    collector = receiver.Receiver()
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 8, 300, otel=on(collector))
    more = iter(jobs[5:])

    def given_up():
        with contextlib.suppress(StopIteration):  # a try counts only while others get answers
            record(landing, next(more).id, ago="7 min")
        return [p for p in receiver.questions(collector.spans(), jobs[0].id) if p[0].failed == "given_up"]

    path = rig.wait_for(given_up, 90, every=0.5)[0]
    fetcher.kill()
    root = path[0]
    assert root.name == "question jdl" and root.status == receiver.ERROR
    assert [root.attributes[k] for k in ("alice.question.given_up", "alice.question.result", "alice.question.in_vain")] == [1, "in_vain", "no_jdl"]
    assert root.attributes["alice.question.attempt"] >= 5, "five tries, and those that did not count"


def test_a_text_that_is_withheld_is_an_error_of_its_span(image, key, landing, tmp_path):
    left = f"{int(time.time()) - 3590} [trace     ]: connecting with password=ab;Tr0ub4dor"
    stub = rig.Stub(image, key, [ran(JOB, left)], tmp_path)
    dictionary(landing)
    record(landing, JOB, ago="7 min")
    collector = receiver.Receiver()
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 100, 4, 30, otel=on(collector))
    found = rig.wait_for(lambda: [s for s in collector.spans() if s.name == "mask and pack the text"], 60, every=0.5)
    fetcher.kill()
    assert found[0].failed == "text_withheld" and found[0].attributes["alice.text.withheld"] == "password with a value"
    assert b"Tr0ub4dor" not in b"".join(collector.bodies)


def test_a_row_that_the_database_refuses_is_an_error_and_its_log_line_has_the_path(image, key, landing, tmp_path):
    jobs = jobs_of(3)
    refused = jobs[1].id
    record(landing, *[j.id for j in jobs], ago="7 min")
    landing.execute(f"ALTER TABLE mon_jdls ADD CONSTRAINT no CHECK (job_id <> {refused})")
    stub = rig.Stub(image, key, jobs, tmp_path)
    collector = receiver.Receiver()
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 100, 4, 30, otel=on(collector))

    def said():
        return [p for p in receiver.questions(collector.spans(), refused) if p[0].name == "question jdl" and p[0].status == receiver.ERROR]

    path = rig.wait_for(said, 60, every=0.5)[0]
    spans = collector.spans()
    log = fetcher.log.read_text()
    fetcher.kill()
    assert path[0].failed == "refused"
    line = re.search(rf"jdl of {refused}: noted as done without a row.* trace_id=([0-9a-f]{{32}}) span_id=([0-9a-f]{{16}})$", log, re.MULTILINE)
    assert line and line.groups() == (path[0].trace.hex(), path[0].id.hex())
    refusing = [s for s in spans if s.name == "database write" and s.status == receiver.ERROR]
    assert refusing and all(s.attributes["db.response.status_code"] == "23514" for s in refusing)


def test_an_answer_that_is_dropped_because_the_lease_ended_says_so(image, key, landing, tmp_path):
    """Writes are held up by a lock while answers wait for the writer; then the lease ends, and they are dropped."""
    jobs = jobs_of(100)
    record(landing, *[j.id for j in jobs], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    collector = receiver.Receiver()
    with contextlib.closing(landing.connect()) as holding:
        holding.autocommit = False
        holding.cursor().execute("LOCK TABLE job_info IN EXCLUSIVE MODE")  # whoever only reads goes on
        fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 30, 4, 30, otel=on(collector))
        rig.wait_for(lambda: len(stub.requests()) > 30, 60)
        landing.execute("SELECT pg_terminate_backend(pid) FROM pg_locks WHERE locktype = 'advisory'")  # who holds it: the fetcher's `hold`
        rig.wait_for(lambda: "no database, so no requests" in fetcher.log.read_text(), 30)
        holding.rollback()

    dropped = rig.wait_for(lambda: [p for p in receiver.paths(collector.spans()).values() if p[0].failed == "lease_ended"], 60, every=0.5)
    fetcher.kill()
    assert all(p[0].name.startswith("question ") for p in dropped)
    assert any(s.name == "write answers" and s.attributes["alice.write.dropped"] for s in collector.spans())
    assert "the lease has ended" in fetcher.log.read_text()


def test_a_first_question_that_comes_late_is_an_error(image, key, landing, tmp_path):
    """Late as JobDetailsLate alerts: more than 1,200 s, here 20, for the first question after a job had become due."""
    jobs = jobs_of(90)
    record(landing, *[j.id for j in jobs[:5]], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    collector = receiver.Receiver()
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 2, 1, 60, otel=on(collector))
    rig.wait_for(lambda: complete(landing) == 5, 60)
    record(landing, *[j.id for j in jobs[5:]], ago="7 min")  # found by a later look: no backlog

    def late():
        return [p for p in receiver.paths(collector.spans()).values() if p[0].failed == "late"]

    found = rig.wait_for(late, 90, every=1)
    fetcher.kill()
    assert all(not p[0].attributes["alice.question.backlog"] and p[0].attributes["alice.question.waited_seconds"] > 20 for p in found)


def rates(image, key, server, tmp_path, name, jobs, otel, seconds=8, limit=100) -> tuple[float, float]:
    """Requests a second at full speed, and how long it takes to end on SIGTERM. Every answer is a row."""
    stub = rig.Stub(image, key, jobs, tmp_path, f"stub-{name}")
    stub.tell("delay 10")
    with server.database() as landing:
        rig.psql(landing, rig.TABLES)
        rig.psql(landing, rig.INDEXES)
        record(landing, *[j.id for j in jobs])
        fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, name, limit, 8, 30, otel=otel)
        rig.wait_for(lambda: "at full speed" in fetcher.log.read_text(), 60)
        time.sleep(2)
        begin, rows = time.time(), landing.rows("SELECT (SELECT count(*) FROM mon_jdls) + (SELECT count(*) FROM trace)")[0][0]
        time.sleep(seconds)
        end, rows = time.time(), landing.rows("SELECT (SELECT count(*) FROM mon_jdls) + (SELECT count(*) FROM trace)")[0][0] - rows
        ended = fetcher.stop()
    asked = sum(begin <= r.at < end and r.kind != "connect" for r in stub.requests()) / (end - begin)
    stub.stop()
    assert rows / (end - begin) > 0.85 * asked, f"{name}: the rows keep up"
    return asked, ended


def test_a_receiver_that_will_not_take_them_costs_no_question_no_row_and_no_time_at_the_end(image, key, server, tmp_path):
    jobs = jobs_of(3000)
    without, ended = rates(image, key, server, tmp_path, "without", jobs, None)
    for mode in ("away", "refuse", "slow", "hangup", "stall", "flood"):
        collector = None if mode == "away" else receiver.Receiver(mode)
        to = f"http://127.0.0.1:{rig.free_port()}" if collector is None else collector.endpoint
        asked, took = rates(image, key, server, tmp_path, mode, jobs, on(to))
        log = (tmp_path / f"{mode}.log").read_text()
        print(f"{mode}: {asked:.1f} requests a second ({without:.1f} without paths), ends in {took:.2f} s ({ended:.2f})")
        assert asked > 0.9 * without, mode
        assert took < ended + 1, mode
        assert log.count("the receiver does not take the paths") == 1, (mode, log)
        assert not re.search(r"Exception: |^\s+at |SEVERE|WARNING", log, re.MULTILINE), (mode, log)
        if collector:
            assert collector.asked and not collector.bodies
            collector.stop()


def test_a_receiver_that_takes_them_again_is_said_and_counted(image, key, landing, tmp_path):
    jobs = jobs_of(200)
    record(landing, *[j.id for j in jobs[:100]], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    collector = receiver.Receiver("refuse")
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 50, 4, 30, otel=on(collector, OTEL_EXPORTER_OTLP_TIMEOUT="500"))
    rig.wait_for(lambda: "does not take the paths" in fetcher.log.read_text(), 60)
    collector.mode = "take"
    record(landing, *[j.id for j in jobs[100:]], ago="7 min")
    rig.wait_for(lambda: "takes the paths again" in fetcher.log.read_text(), 60)

    def counted():
        m = fetcher.metrics()
        sent, failed = (m[f'job_details_path_spans_exported_total{{result="{r}"}}'] for r in ("sent", "failed"))
        return sent > 0 and failed > 0 and sent + failed <= m["job_details_path_spans_total"]

    rig.wait_for(counted, 30)
    fetcher.kill()


def test_an_answer_that_never_ends_holds_one_export_at_a_time(image, key, landing, tmp_path):
    """The Java client's time limit ends with the head of an answer: what stalls after it would never end. One export at a time,
    given up after a minute, here 6 s; and when the receiver starts again, the paths arrive again."""
    jobs = jobs_of(600)
    record(landing, *[j.id for j in jobs], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    collector = receiver.Receiver("stall")
    otel = on(collector, OTEL_BSP_EXPORT_TIMEOUT="500", OTEL_EXPORTER_OTLP_TIMEOUT="500")
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 50, 4, 10, otel=otel)
    rig.wait_for(lambda: collector.stalled, 30, every=0.05)
    time.sleep(4)
    assert collector.most_stalled == 1, "one at a time, however long it takes"
    assert len(list(Path(f"/proc/{fetcher.process.pid}/fd").iterdir())) < 100
    rig.wait_for(lambda: collector.most_stalled == 2, 20)  # the first is given up
    collector.mode = "take"
    collector.release()
    rig.wait_for(lambda: "takes the paths again" in fetcher.log.read_text() and collector.bodies, 30)
    assert fetcher.log.read_text().count("does not take the paths") == 1
    rig.wait_for(lambda: complete(landing) == len(jobs), 60)
    fetcher.kill()


def test_an_answer_of_100_mb_is_cut_off_and_costs_no_row(image, key, landing, tmp_path):
    jobs = jobs_of(200)
    record(landing, *[j.id for j in jobs], ago="7 min")
    stub = rig.Stub(image, key, jobs, tmp_path)
    collector = receiver.Receiver("flood")
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 50, 4, 30, otel=on(collector))
    rig.wait_for(lambda: complete(landing) == len(jobs) and len(collector.flooded) >= 3, 60)
    memory = fetcher.most_memory_mb()
    fetcher.kill()
    assert max(collector.flooded) < receiver.FLOOD / 4, "the exporter reads 4 MiB of an answer and hangs up"
    assert memory < 700, memory


def cost(image, key, server, tmp_path, name, jobs, otel, seconds=20) -> dict:
    """What 200 questions a second cost with these variables, per question."""
    stub = rig.Stub(image, key, jobs, tmp_path, f"stub-{name}")
    stub.tell("delay 10")
    collector = receiver.Receiver() if otel is not None else None
    with server.database() as landing:
        rig.psql(landing, rig.TABLES)
        rig.psql(landing, rig.INDEXES)
        record(landing, *[j.id for j in jobs])
        variables = on(collector, otel, OTEL_BSP_SCHEDULE_DELAY="5000", OTEL_TRACES_SAMPLER_ARG="0.02") if collector else None
        fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, name, 200, 8, 30, otel=variables)
        rig.wait_for(lambda: "at full speed" in fetcher.log.read_text(), 60)
        time.sleep(10)  # what Java compiles of itself while it starts is not the price of a question
        begin, cpu = time.time(), fetcher.cpu_seconds()
        bodies = len(collector.bodies) if collector else 0
        time.sleep(seconds)
        end, cpu = time.time(), fetcher.cpu_seconds() - cpu
        taken = collector.bodies[bodies:] if collector else []
        memory = fetcher.most_memory_mb()
        fetcher.kill()
    asked = sum(begin <= r.at < end and r.kind != "connect" for r in stub.requests())
    stub.stop()
    spans, kinds = 0, {}
    if collector:
        everything, collector.bodies = collector.bodies, taken
        spans = len(collector.spans())
        collector.bodies = everything
        kinds = by_kind(collector.spans())
        collector.stop()
    return {
        "questions a second": round(asked / (end - begin), 1),
        "processor, ms a question": round(1000 * cpu / asked, 2),
        "cores": round(cpu / (end - begin), 2),
        "most memory, MB": memory,
        "spans a question": round(spans / asked, 2),
        "bytes a question": round(sum(map(len, taken)) / asked),
        "paths": kinds,
    }


def by_kind(spans: list[receiver.Span]) -> dict:
    """Of the paths of questions, by their kind: how many spans each, and how long they took from the first to the last."""
    found: dict[str, list] = {}
    for path in receiver.paths(spans).values():
        if path[0].parent == b"" and path[0].name.startswith("question "):
            found.setdefault(path[0].name, []).append(path)
    numbers = {}
    for name, paths in sorted(found.items()):
        seconds = sorted(path[0].seconds for path in paths)
        numbers[name] = {
            "paths": len(paths),
            "spans each": round(sum(map(len, paths)) / len(paths), 2),
            "seconds at 50/90/99% and the most": [round(seconds[int(len(seconds) * q)], 3) for q in (0.5, 0.9, 0.99)] + [round(seconds[-1], 3)],
        }
    return numbers


def test_what_the_paths_cost(image, key, server, tmp_path):
    """Printed for docs/operations/job-details-fetcher.md, at 200 questions a second against the stand-in, without texts
    (no dictionary). Nothing is asserted that a busy machine could miss."""
    jobs = jobs_of(8000)
    result = {
        name: cost(image, key, server, tmp_path, name.replace(" ", "-"), jobs, sampler)
        for name, sampler in (("without paths", None), ("0.02 of them", "parentbased_traceidratio"), ("all of them", ALWAYS))
    }
    for name, numbers in result.items():
        print(f"{name}: " + ", ".join(f"{what} {value}" for what, value in numbers.items() if what != "paths"))
        for kind, of_one in numbers["paths"].items():
            print(f"{name}, {kind}: " + ", ".join(f"{what} {value}" for what, value in of_one.items()))
    assert result["all of them"]["spans a question"] > 3 > result["without paths"]["spans a question"]
