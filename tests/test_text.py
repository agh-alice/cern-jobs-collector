"""The text of each trace in trace_text: masked, without what trace_usage gives back, packed with a dictionary; written with
every row of trace, never deleted, and never at the cost of the row of trace or of its course. What happens to a text is tested
in tests/java/TextUnits.java."""

from __future__ import annotations

import collections
import dataclasses
import hashlib
import os
import random
import re
import subprocess
import time
import zlib

import pytest
import rig
import world
from test_reruns import FASTER, JOB, noted, read_again, record, report, runs_again, trace
from test_rows import check_metrics
from test_usage import courses, started

#: the most bytes of UTF-8 that a text is kept with
LIMIT = 1 << int(re.search(r"static final int LIMIT = 1 << (\d+);", (rig.REPO / "src/TraceText.java").read_text())[1])
#: made up, as TextTool would make one
WORDS = b"1700000000 [state     ]: Job state transition from WAITING to ASSIGNED |=| procinfotime: \n1700000000 [trace     ]: Running JAliEn JobAgent\n"
CIPHER = "-----BEGIN SEALED CIPHER-----\nAb3dEf6hIj9lMn2pQr5t\n-----END SEALED CIPHER-----"


def dictionary(landing, number=1, words=WORDS):
    landing.execute("INSERT INTO trace_text_dictionary (dictionary, words, made_at, packed_mean) VALUES (%s, %s, now(), 100)", (number, words))


def texts(landing) -> dict[int, str]:
    """As the loader reads them."""
    found = {}
    for job, words, packed, md5 in landing.rows("SELECT job_id, words, packed, md5 FROM trace_text JOIN trace_text_dictionary USING (dictionary)"):
        unpacking = zlib.decompressobj(zdict=bytes(words))
        out = unpacking.decompress(bytes(packed), LIMIT)
        assert unpacking.eof and hashlib.md5(out).hexdigest() == md5
        found[job] = out.decode()
    return found


def proc(at: int, core: int, rng: random.Random, mhz=2095) -> str:
    """A line as CERN's agent writes it: the time as hours is its RUNTIME, the cost its CPU time by the processor's speed."""
    cpu, rss, virtual, disk = round(rng.uniform(0, core), 2), rng.uniform(100, 4000), rng.uniform(4000, 9000), rng.randrange(10, 500)
    hours = f"{core // 3600:02d}:{core % 3600 // 60:02d}:{core % 60:02d}"
    return (
        f"{at} [proc      ]: {hours} {core} {rng.uniform(5, 130):.2f} {rng.uniform(0, 9):.2f} {cpu:.2f} {rss:.2f} {virtual:.2f} 8 6 {mhz} {cpu * mhz / 1000:.2f} "
        f"{rss + 100:.2f} {virtual + 100:.2f} {disk} {disk + 5}"
    )


def rebuilt(start: int, course: dict, first: str) -> list[str]:
    """Each line of a course after the first, from the lists of trace_usage and what the first says of the processor."""
    cores, family, mhz = first.split("]: ")[1].split(" ")[7:10]
    lines = []
    for i in range(1, len(course["run_seconds"])):
        core, cpu = course["core_seconds"][i], round(course["cpu_seconds"][i], 2)  # a real has the two decimals to 131,072
        hours = f"{core // 3600:02d}:{core % 3600 // 60:02d}:{core % 60:02d}"
        values = [course[name][i] for name in ("cpu_percent", "memory_percent", "cpu_seconds", "rss_mb", "virtual_mb")]
        peaks = [f"{course['rss_max_mb'][i]:.2f}", f"{course['virtual_max_mb'][i]:.2f}", str(course["disk_mb"][i]), str(course["disk_max_mb"][i])]
        lines.append(
            f"{start + course['run_seconds'][i]} [proc      ]: {hours} {core} "
            + " ".join(f"{v:.2f}" for v in values)
            + f" {cores} {family} {mhz} {cpu * float(mhz) / 1000:.2f} "
            + " ".join(peaks)
        )
    return lines


def with_course(job: world.Job, run: world.Run, n: int, rng: random.Random, *more: str, earlier: tuple[str, ...] = ()) -> world.Job:
    """The job with `n` lines of the course of its last run, those of an earlier one, and more lines; none of its own."""
    rest = [x for x in job.trace.splitlines() if "[proc" not in x]
    lines = [proc(started(run) + 5 + 600 * i, 8 * (5 + 600 * i), rng) for i in range(n)]
    return dataclasses.replace(job, trace="\n".join([*rest, *earlier, *lines, *more]) + "\n")


def ran(job_id: int, *more: str, n=3, run: world.Run | None = None) -> world.Job:
    run = run or world.Run(end=int(time.time()) - 3600, wall=20_000)
    return with_course(world.ran(job_id, run), run, n, random.Random(job_id), *more)


def fetching(image, key, stub, landing, tmp_path, name="fetcher", **options) -> rig.Fetcher:
    return rig.Fetcher(image, key, stub.port, landing, tmp_path, name, 120, 8, FASTER, **options)


def counts(fetcher) -> list[float]:
    """[rows, texts the mask has touched, traces without their text]"""
    m = fetcher.metrics()
    return [m["job_details_text_rows_total"], m["job_details_text_masked_total"], m["job_details_text_refused_total"]]


def withheld(fetcher) -> dict[str, float]:
    return {name.split('"')[1]: n for name, n in fetcher.metrics().items() if name.startswith("job_details_text_withheld_total") and n}


def test_a_text_is_written_with_its_row_of_trace_and_gives_back_every_line_with_the_tables(image, key, landing, tmp_path):
    once, twice, none, hiding = JOB, JOB + 1, JOB + 2, JOB + 3
    now = int(time.time())
    run = world.Run(end=now - 3600, wall=20_000)
    first = world.Run(end=now - 30_000, state="ERROR_E", wall=1000)
    rng = random.Random(1)
    earlier = tuple(proc(started(first) + 600 * i, 8 * 600 * i, rng) for i in range(3))
    secret = f"{now - 3590} [trace     ]: xrdcp root://se.example.org//a/b?authz={CIPHER} /tmp/f"
    jobs = {
        once: ran(once, n=20, run=run),
        twice: with_course(world.ran(twice, first, run), run, 5, rng, earlier=earlier),
        none: ran(none, n=0, run=run),
        hiding: ran(hiding, secret, run=run),
    }
    stub = rig.Stub(image, key, list(jobs.values()), tmp_path)
    dictionary(landing)
    record(landing, *jobs)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: len(texts(landing)) == 4 and all(noted(landing, job)[0] for job in jobs), 60)
    got, lists = texts(landing), courses(landing)

    for job in (once, twice, none):
        kept = got[job].splitlines()
        given = rebuilt(started(run), lists[job], next(x for x in jobs[job].trace.splitlines() if x.startswith(f"{started(run) + 5} [proc"))) if job != none else []
        assert collections.Counter(kept) + collections.Counter(given) == collections.Counter(jobs[job].trace.splitlines()), "every line, once"
    assert [len(lists[job]["run_seconds"]) for job in (once, twice, none, hiding)] == [20, 5, 0, 3]
    assert sum("[proc" in x for x in got[once].splitlines()) == 1 and sum("[proc" in x for x in got[twice].splitlines()) == 4, "the earlier run's stay"
    assert got[none] == jobs[none].trace
    assert "authz=<masked envelope> /tmp/f" in got[hiding] and "Ab3dEf6h" not in got[hiding] and "SEALED" not in got[hiding]
    assert read_again(fetcher) == [0, 0, 0]
    # packed by the dictionary of the table, and as agreed there
    assert landing.rows("SELECT DISTINCT dictionary FROM trace_text") == [(1,)]
    assert landing.rows("SELECT attstorage FROM pg_attribute WHERE attrelid = 'trace_text'::regclass AND attname = 'packed'") == [("e",)]
    rig.wait_for(lambda: counts(fetcher) == [4, 1, 0], 20)
    m = fetcher.metrics()
    assert m["job_details_text_plain_bytes_total"] == sum(len(text.encode()) for text in got.values())
    assert m["job_details_text_packed_bytes_total"] == landing.rows("SELECT sum(octet_length(packed)) FROM trace_text")[0][0]
    assert m["job_details_text_dictionary"] == 1 and m["job_details_text_dictionary_packed_bytes"] == 100 and m["job_details_text_mean_packed_bytes"] > 0
    assert withheld(fetcher) == {}
    share = (rig.REPO / "scripts/sql/text.sql").read_text()  # what `make verify` asks
    ((traces, with_text, number, packed, made),) = landing.rows(share)
    assert (traces, float(with_text), number, made) == (4, 100.0, 1, 100) and packed > 0
    check_metrics(fetcher.page("metrics"))
    page = fetcher.page("metrics")
    assert "Ab3dEf6h" not in fetcher.log.read_text() + page and "se.example.org" not in fetcher.log.read_text() + page
    fetcher.kill()


def test_without_a_dictionary_no_text_is_kept_and_one_is_taken_up_as_it_comes(image, key, landing, tmp_path):
    before, after = JOB, JOB + 1
    stub = rig.Stub(image, key, [ran(before), ran(after)], tmp_path)
    record(landing, before)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: trace(landing, before), 60)
    time.sleep(2.5)  # it looks every second here
    assert fetcher.log.read_text().count("no dictionary yet") == 1
    assert landing.rows("SELECT (SELECT count(*) FROM trace_text), (SELECT count(*) FROM trace_text_dictionary)") == [(0, 0)]
    assert counts(fetcher) == [0, 0, 0] and fetcher.metrics()["job_details_text_dictionary"] == 0
    dictionary(landing, 7)
    rig.wait_for(lambda: "packed with dictionary 7" in fetcher.log.read_text(), 20)
    record(landing, after)
    rig.wait_for(lambda: trace(landing, after), 60)
    rig.wait_for(lambda: list(texts(landing)) == [after], 20)
    fetcher.kill()


def test_a_text_is_replaced_as_a_whole_when_the_row_of_trace_is_and_left_when_that_is_left(image, key, landing, tmp_path):
    again, late = JOB, JOB + 1
    now = int(time.time())
    first = world.Run(end=now - 7200, state="ERROR_E", host="first.example", wall=1000)
    second = world.Run(end=now - 3600, host="second.example", wall=1000)
    stub = rig.Stub(image, key, [ran(again, run=first), ran(late)], tmp_path)
    dictionary(landing)
    record(landing, again, late)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: len(texts(landing)) == 2 and noted(landing, late) == (True, True, "DONE") and noted(landing, again) == (True, True, "ERROR_E"), 60)
    assert "first.example" in texts(landing)[again]

    def version(job):
        return landing.rows("SELECT xmin::text FROM trace_text WHERE job_id = %s", (job,))[0][0]

    unchanged = version(late)
    report(landing, late)  # a job that only reported late: its trace is the same, and nothing is written again
    rig.wait_for(lambda: read_again(fetcher)[1] == 1, 60)
    assert version(late) == unchanged
    both = with_course(world.ran(again, first, second), second, 4, random.Random(2))
    runs_again(stub, landing, both)
    rig.wait_for(lambda: read_again(fetcher)[0] == 1, 60)
    kept = texts(landing)[again]
    assert "second.example" in kept and "first.example" in kept and sum("[proc" in x for x in kept.splitlines()) == 1
    assert counts(fetcher) == [3, 0, 0]
    fetcher.kill()


def test_a_text_in_which_the_search_finds_something_is_withheld(image, key, landing, tmp_path):
    """The mask takes a value to end at a semicolon; the search behind it does not."""
    left = f"{int(time.time()) - 3590} [trace     ]: connecting with password=ab;Tr0ub4dor"
    stub = rig.Stub(image, key, [ran(JOB, left)], tmp_path)
    dictionary(landing)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: trace(landing, JOB) and texts(landing), 60)
    assert texts(landing) == {JOB: "text withheld: password with a value"}
    assert len(courses(landing)[JOB]["run_seconds"]) == 3, "the course is written"
    rig.wait_for(lambda: withheld(fetcher) == {"password with a value": 1}, 20)
    assert counts(fetcher) == [1, 0, 0]
    assert "Tr0ub4dor" not in fetcher.log.read_text() + fetcher.page("metrics")
    fetcher.kill()


BROKEN = {
    "missing": ("DROP TABLE trace_text", None),
    "not allowed": ("REVOKE INSERT, UPDATE, DELETE ON trace_text FROM mon_user", "GRANT INSERT, UPDATE, DELETE ON trace_text TO mon_user"),
    "a trigger": (
        "CREATE FUNCTION no() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE ''no''; END'; CREATE TRIGGER no BEFORE INSERT ON trace_text FOR EACH ROW EXECUTE FUNCTION no()",
        "DROP TRIGGER no ON trace_text",
    ),
}


@pytest.mark.parametrize("trouble", BROKEN)
def test_a_table_of_texts_that_cannot_be_written_costs_no_row_of_trace_and_no_course(image, key, landing, tmp_path, trouble):
    """And is tried again: once it can be written, the texts come again, without a restart."""
    harm, mend = BROKEN[trouble]
    dictionary(landing)
    landing.execute(harm)
    first, later = [JOB, JOB + 1, JOB + 2], JOB + 3
    stub = rig.Stub(image, key, [ran(job) for job in [*first, later]], tmp_path)
    record(landing, *first)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: all(trace(landing, job) for job in first), 60)
    assert all(noted(landing, job)[0] for job in first)
    assert sorted(courses(landing)) == first and all(len(c["run_seconds"]) == 3 for c in courses(landing).values())
    rig.wait_for(lambda: counts(fetcher) == [0, 0, 3], 20)
    assert "trace_text cannot be written" in fetcher.log.read_text() and "trace_usage cannot be written" not in fetcher.log.read_text()
    assert fetcher.metrics()["job_details_usage_refused_total"] == 0, "no trouble of the courses, whose alert goes by this"

    if mend:
        assert texts(landing) == {}
        landing.execute(mend)
    else:
        rig.psql(landing, rig.TABLES)
    time.sleep(2 * 60 / FASTER)
    record(landing, later)
    rig.wait_for(lambda: trace(landing, later), 60)
    rig.wait_for(lambda: list(texts(landing)) == [later], 20)
    fetcher.kill()


def test_a_text_that_the_database_refuses_leaves_the_row_of_trace_and_the_course(image, key, landing, tmp_path):
    """The line that it is not kept stands for it, which also replaces what an earlier run has left."""
    refused, fine = JOB, JOB + 1
    dictionary(landing)
    landing.execute("ALTER TABLE trace_text ADD CONSTRAINT refused CHECK (job_id <> %s OR octet_length(packed) < 60)", (refused,))  # the line passes
    stub = rig.Stub(image, key, [ran(refused), ran(fine)], tmp_path)
    record(landing, refused, fine)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: trace(landing, refused) and trace(landing, fine) and len(texts(landing)) == 2, 60)
    assert texts(landing)[refused] == "text not kept: could not be made" and "JobAgent" in texts(landing)[fine]
    assert all(len(c["run_seconds"]) == 3 for c in courses(landing).values())
    rig.wait_for(lambda: counts(fetcher) == [1, 0, 1], 20)
    assert fetcher.metrics()["job_details_usage_refused_total"] == 0
    assert "refuses its text" in fetcher.log.read_text() and "trace_text cannot be written" not in fetcher.log.read_text()
    assert "Failing row" not in fetcher.log.read_text(), "the row that the database quotes holds the text"
    fetcher.kill()


def test_where_the_course_cannot_be_written_the_text_keeps_its_lines(image, key, landing, tmp_path):
    """Or they would be nowhere: from when trace_usage is known to refuse. The texts of the batch that finds it out have gone
    without them."""
    first, later = JOB, JOB + 1
    dictionary(landing)
    landing.execute("DROP TABLE trace_usage")
    jobs = {job: ran(job, n=5) for job in (first, later)}
    stub = rig.Stub(image, key, list(jobs.values()), tmp_path)
    record(landing, first)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: "trace_usage cannot be written" in fetcher.log.read_text() and texts(landing), 60)
    record(landing, later)
    rig.wait_for(lambda: trace(landing, later) and len(texts(landing)) == 2, 60)
    assert texts(landing)[later] == jobs[later].trace
    assert counts(fetcher)[2] == 0
    fetcher.kill()


def test_where_no_course_is_kept_the_text_keeps_its_lines(image, key, landing, tmp_path):
    dictionary(landing)
    job = ran(JOB, n=5)
    stub = rig.Stub(image, key, [job], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path, keep_usage="false")
    rig.wait_for(lambda: trace(landing, JOB) and texts(landing), 60)
    assert texts(landing) == {JOB: job.trace}
    fetcher.kill()


def test_while_it_is_not_known_whether_there_is_a_dictionary_the_texts_are_counted_as_refused(image, key, landing, tmp_path):
    before, after = JOB, JOB + 1
    dictionary(landing)
    landing.execute("REVOKE SELECT ON trace_text_dictionary FROM mon_user")
    stub = rig.Stub(image, key, [ran(before), ran(after)], tmp_path)
    record(landing, before)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: trace(landing, before), 60)
    rig.wait_for(lambda: counts(fetcher) == [0, 0, 1], 20)
    assert "trace_text_dictionary cannot be read" in fetcher.log.read_text()
    landing.execute("GRANT SELECT ON trace_text_dictionary TO mon_user")
    rig.wait_for(lambda: "packed with dictionary 1" in fetcher.log.read_text(), 20)  # asked every second, not every minute
    record(landing, after)
    rig.wait_for(lambda: list(texts(landing)) == [after], 60)
    assert counts(fetcher) == [1, 0, 1]
    fetcher.kill()


#: by what every row of trace_text can be refused, and the number of the dictionary that the program writes
EVERY_ROW_REFUSED = {
    "a new column that has to be filled": (["ALTER TABLE trace_text ADD COLUMN one_more int NOT NULL"], 1),
    "a constraint for some, a trigger for the others": ([
        "ALTER TABLE trace_text ADD CONSTRAINT refused CHECK (octet_length(packed) < 20)",
        "CREATE FUNCTION no() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN IF octet_length(NEW.packed) < 20 THEN RAISE ''no''; END IF; RETURN NEW; END'",
        "CREATE TRIGGER no BEFORE INSERT ON trace_text FOR EACH ROW EXECUTE FUNCTION no()",
    ], 1),
    "a dictionary that is not there": ([], 99),
}  # fmt: skip


@pytest.mark.parametrize("trouble", EVERY_ROW_REFUSED)
def test_a_table_of_texts_that_refuses_every_row_is_left_alone(image, server, landing, tmp_path, trouble):
    harms, number = EVERY_ROW_REFUSED[trouble]
    dictionary(landing)
    for harm in harms:
        landing.execute(harm)
    record(landing, *range(JOB, JOB + 80))
    process = image.java("OneBatch", server.port, landing.name, tmp_path / "parser", JOB, 40, number, stdout=subprocess.PIPE, text=True)
    said = process.communicate(timeout=120)[0]
    assert process.returncode == 0, said
    after = [x[x.index(" written ") + 1 :] for x in said.splitlines() if " written " in x and " refused " in x]
    assert after == ["written 40 refused 0 texts 0 without 40", "written 40 refused 0 texts 0 without 80", "written 0 refused 0 texts 0 without 80"], said
    assert landing.rows("SELECT count(*), (SELECT count(*) FROM trace_usage WHERE cardinality(run_seconds) = 1), (SELECT count(*) FROM trace_text) FROM trace") == [(80, 40, 0)]
    errors = [x for x in (server.root / "log").read_text().splitlines() if "ERROR:" in x]
    assert 1 <= len(errors) <= 10, errors


def test_switched_off_it_does_not_touch_the_tables(image, key, landing, tmp_path):
    landing.execute("DROP TABLE trace_text, trace_text_dictionary")  # any statement that named them would fail
    stub = rig.Stub(image, key, [ran(JOB)], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path, keep_text="false")
    rig.wait_for(lambda: trace(landing, JOB), 60)
    assert counts(fetcher) == [0, 0, 0] and "trace_text" not in fetcher.log.read_text()
    fetcher.kill()


# --- the step that makes the tables, and the program that makes dictionaries


def test_the_tables_are_made_empty_and_once_and_never_stop_the_step(server):
    with server.database(tables=False) as db:
        rig.psql(db, rig.TABLES)
        assert db.rows("SELECT (SELECT count(*) FROM trace_text), (SELECT count(*) FROM trace_text_dictionary)") == [(0, 0)]
        uncommented = (
            "SELECT attrelid::regclass::text, attname FROM pg_attribute WHERE attrelid IN ('trace_text'::regclass, 'trace_text_dictionary'::regclass) "
            "AND attnum > 0 AND col_description(attrelid, attnum) IS NULL"
        )
        assert db.rows(uncommented) == []
        reader = db.connect()
        reader.autocommit = False
        reader.cursor().execute("LOCK TABLE trace_text, trace_text_dictionary IN ACCESS SHARE MODE")
        began = time.monotonic()
        rig.psql(db, rig.TABLES)  # nothing to do, and nothing to wait for
        assert time.monotonic() - began < 2
        reader.close()
    with server.database(tables=False) as db:
        db.execute("CREATE TYPE trace_text_dictionary AS ENUM ('in the way')")
        rig.psql(db, rig.TABLES)  # a text is not worth the fetcher's start
        assert db.rows("SELECT to_regclass('trace_text'), to_regclass('trace_usage') IS NOT NULL, (SELECT count(*) > 0 FROM site_names)") == [(None, True, True)]


def started_tool(image, landing, tmp_path, *args, name="tool"):
    """As the scripts run it in the fetcher's container, with its input held open."""
    env = {
        "PATH": os.environ["PATH"], "HOME": str(tmp_path), "STATE_DIR": str(tmp_path / "state"), "POSTGRES_HOST": "127.0.0.1",
        "POSTGRES_PORT": str(landing.server.port), "POSTGRES_DB": landing.name, "POSTGRES_USER": "mon_user", "POSTGRES_PASSWORD": "unused",
    }  # fmt: skip
    (tmp_path / "state").mkdir(exist_ok=True)
    with (tmp_path / f"{name}.out").open("wb") as out, (tmp_path / f"{name}.err").open("wb") as err:
        return image.java("TextTool", *args, env=env, stdin=subprocess.PIPE, stdout=out, stderr=err)


def tool(image, landing, tmp_path, *args, name="tool") -> subprocess.CompletedProcess:
    process = started_tool(image, landing, tmp_path, *args, name=name)
    process.wait(120)
    return subprocess.CompletedProcess(args, process.returncode, (tmp_path / f"{name}.out").read_bytes(), (tmp_path / f"{name}.err").read_bytes())


def test_one_dictionary_program_at_a_time_and_it_ends_with_its_input(image, landing, tmp_path):
    """There is nothing to read: it waits, up to 5 minutes, unless its input closes, as when Ctrl-C ends a kubectl exec."""
    (tmp_path / "state" / "traces").mkdir(parents=True)
    one = started_tool(image, landing, tmp_path, "dictionary", 200, 5, name="one")
    rig.wait_for(lambda: (tmp_path / "state" / "dictionary.lock").exists(), 30)
    time.sleep(1)
    other = tool(image, landing, tmp_path, "dictionary", 200, 1, name="other")
    assert other.returncode != 0 and b"another dictionary is being made here" in other.stderr, other.stderr
    assert one.poll() is None
    one.stdin.close()
    assert one.wait(20) == 2
    assert b"its input is closed: ending" in (tmp_path / "one.out").read_bytes()


def traces_of_a_pod(tmp_path, more=lambda i: ""):
    """200 files as the fetcher has them for a moment, in the order of their numbers, with names and secrets in them."""
    people = ["alovelace", "bkernighan", "cshannon"]
    for i in range(200):
        traces = tmp_path / "state" / "traces" / str(i // 100)
        traces.mkdir(parents=True, exist_ok=True)
        person = people[i % 3]
        text = (
            ran(JOB + i).trace
            + more(i)
            + (
                f"1700000001 [trace     ]: xrdcp root://wn{i}.site.example.ch//a?authz={CIPHER} and token=Zq9fLk2mXy{i:04d} for {person}\n"
                f"1700000002 [trace     ]: Downloading /alice/cern.ch/user/x/{person}/macro.C on wn{i}.site.example.ch\n"
                + ("1700000003 [trace     ]: password=ab;Tr0ub4dor\n" if i == 5 else "")
            )
        )
        (traces / f"{JOB + i}.log").write_text(text)


def test_a_dry_run_says_what_it_saw_and_writes_nothing(image, landing, tmp_path):
    traces_of_a_pod(tmp_path)
    (tmp_path / "state" / "traces" / "0" / "1.log").write_text(ran(JOB).trace * 2000)  # above 1 MiB: not read
    landing.execute("DROP TABLE trace_text, trace_text_dictionary")  # it needs no database
    made = tool(image, landing, tmp_path, "dictionary", 200, 1, "dry")
    said = made.stdout.decode()
    assert made.returncode == 0, made.stderr
    for told in (
        "200 texts; the mask has touched 200, 100.00%",
        "ms for the mask and",
        "ms for the search",
        "withheld by the search: 1\n",
        "  1: password with a value\n",
        "tried on 39 later ones",
        " packed\n",
        "left in it: 0 of the accounts of persons that these texts name, 0 names of machines",
        "a dry run: nothing is written",
    ):
        assert told in said, (told, said)
    for secret in ("alovelace", "Zq9fLk", "Tr0ub4dor", "JobAgent"):
        assert secret not in said + made.stderr.decode(), "counts only"
    assert tool(image, landing, tmp_path, "dictionary", 200, 1, "wet").returncode != 0


def test_no_dictionary_is_written_in_which_an_account_of_a_person_is_left(image, landing, tmp_path):
    """An account that only the later texts name by its path, which the rules have so not learnt, and that the earlier ones
    have as an ordinary word."""
    traces_of_a_pod(tmp_path, lambda i: "1700000004 [trace     ]: the owner of this job is zaphod and no other\n" + (
        "1700000005 [trace     ]: Downloading /alice/cern.ch/user/z/zaphod/macro.C\n" if i >= 180 else ""))  # fmt: skip
    for dry in ((), ("dry",)):
        made = tool(image, landing, tmp_path, "dictionary", 200, 1, *dry)
        said = made.stdout.decode() + made.stderr.decode()
        assert made.returncode != 0, said
        assert "left in it: 1 of the accounts of persons" in said and "an account of a person is left in the dictionary, it is not written" in said, said
        assert "zaphod" not in said, "counts only"
        assert landing.rows("SELECT count(*) FROM trace_text_dictionary") == [(0,)]


def test_a_dictionary_is_made_of_masked_texts_only_and_a_text_is_read(image, key, landing, tmp_path):
    traces_of_a_pod(tmp_path)
    made = tool(image, landing, tmp_path, "dictionary", 200, 1)
    assert made.returncode == 0, made.stderr
    ((number, words, mean),) = landing.rows("SELECT dictionary, words, packed_mean FROM trace_text_dictionary")
    words = bytes(words).decode(errors="replace")
    assert number == 1 and 500 < len(words.encode()) <= 32768 and 0 < mean < 2000
    assert "JobAgent" in words and "Job state transition" in words
    for secret in ("alovelace", "bkernighan", "cshannon", "example.ch", "Zq9fLk", "Ab3dEf6h", "Tr0ub4dor", "SEALED", "35000"):
        assert secret not in words, secret
    said = made.stdout.decode()
    assert "withheld by the search: 1\n" in said and "0 names of machines" in said and "dictionary 1 written" in said, said
    for secret in ("alovelace", "Zq9fLk", "Tr0ub4dor", "JobAgent"):
        assert secret not in said + made.stderr.decode(), "counts only"
    again = tool(image, landing, tmp_path, "dictionary", 200, 1)
    assert again.returncode == 0 and landing.rows("SELECT dictionary FROM trace_text_dictionary ORDER BY 1") == [(1,), (2,)], again.stderr
    assert tool(image, landing, tmp_path, "dictionary", 99, 1).returncode != 0

    job = ran(JOB, n=1)
    stub = rig.Stub(image, key, [job], tmp_path)
    record(landing, JOB)
    fetcher = fetching(image, key, stub, landing, tmp_path)
    rig.wait_for(lambda: landing.rows("SELECT dictionary FROM trace_text") == [(2,)], 60)
    fetcher.kill()
    read = tool(image, landing, tmp_path, "read", JOB)
    assert read.returncode == 0 and read.stdout.decode() == job.trace, read.stderr
    missing = tool(image, landing, tmp_path, "read", JOB + 1)
    assert missing.returncode != 0 and missing.stdout == b"" and b"no text of job" in missing.stderr
