"""What is written down in two places and has to be the same in both.

The pipeline behind the database was once built against tables made by hand, more forgiving than the collector's, and it
could not load a single real row. tests/collector_schema.sql is what the collector really creates."""

from __future__ import annotations

import hashlib
import json
import re
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
CHART = REPO / "charts/cern-jobs-collector"
SCHEMA = (REPO / "tests/collector_schema.sql").read_text()
COLLECTOR = (CHART / "templates/mlclient.yaml").read_text()
TABLES = (CHART / "files/job-tables.sql").read_text()


def without_comments(sql: str) -> str:
    return "\n".join(line for line in sql.splitlines() if not line.lstrip().startswith("--"))


def created_tables(text: str) -> dict[str, str]:
    """{table: the columns of its CREATE TABLE statement, spacing and case normalized}."""
    found = {}
    for match in re.finditer(r"create\s+table\s+(?:if\s+not\s+exists\s+)?(\w+)\s*\(", text, re.IGNORECASE):
        depth, end = 1, match.end()
        while depth:
            depth += {"(": 1, ")": -1}.get(text[end], 0)
            end += 1
        columns = re.sub(r"\s*([(),])\s*", r"\1", text[match.end() : end - 1])
        found[match.group(1).lower()] = re.sub(r"\s+", " ", columns).strip().lower()
    return found


def added_columns(text: str) -> list[tuple[str, str]]:
    found = re.findall(r"alter\s+table\s+(\w+)\s+add\s+column\s+(?:if\s+not\s+exists\s+)?([^;]+);", text, re.IGNORECASE)
    return [(table, " ".join(definition.lower().split())) for table, definition in found]


def test_the_chart_creates_mon_jdls_as_the_collector_would():
    tables = created_tables(without_comments(SCHEMA))
    assert set(tables) == {"job_info", "mon_jdls", "trace"}
    assert created_tables(COLLECTOR) == {"mon_jdls": tables["mon_jdls"]}


def test_the_chart_adds_the_seq_that_the_tests_run_with():
    # datalake-v2 orders the JDLs of a job by it and refuses to run without it
    ours = added_columns(without_comments(SCHEMA))
    assert ours == [("mon_jdls", "seq bigint generated always as identity")]
    assert added_columns(COLLECTOR) == ours


def test_without_mlclient_the_chart_makes_the_same_tables_but_for_a_site_that_may_be_null():
    ours, theirs = created_tables(without_comments(TABLES)), created_tables(without_comments(SCHEMA))
    assert ours.pop("site_names") == "trace_site text primary key,site text not null"  # ours, not MLClient's
    # ours, as agreed with whoever loads them: a change of a name or a type needs a word with them first
    assert ours.pop("trace_text") == "job_id bigint primary key,dictionary integer not null references trace_text_dictionary,packed bytea not null,md5 text not null"
    assert ours.pop("trace_text_dictionary") == "dictionary integer primary key,words bytea not null,made_at timestamptz not null,packed_mean real"
    # ours, as agreed with whoever reads it further: a change of a name or a type needs a word with them first
    assert ours.pop("trace_usage") == (
        "job_id bigint primary key,run_seconds integer[] not null,core_seconds integer[] not null,cpu_percent real[] not null,cpu_seconds real[] not null,"
        "memory_percent real[] not null,rss_mb real[] not null,virtual_mb real[] not null,disk_mb integer[] not null,"
        "rss_max_mb real[],virtual_max_mb real[],disk_max_mb integer[]"  # NULL: written before they were there
    )
    assert ",site varchar(255)not null" in theirs["job_info"]
    assert ours == {**theirs, "job_info": theirs["job_info"].replace(",site varchar(255)not null", ",site varchar(255)")}
    # the column and the index that MLClient's own step adds
    assert "ALTER TABLE mon_jdls ADD COLUMN seq bigint GENERATED ALWAYS AS IDENTITY" in TABLES
    assert "CREATE INDEX mon_jdls_job_id_idx ON mon_jdls (job_id)" in TABLES and "CREATE INDEX mon_jdls_job_id_idx ON mon_jdls (job_id)" in COLLECTOR


def test_the_mask_is_the_one_that_was_proved():
    """On real texts, 27 and 28 December 2026 (docs/decisions/0013). A change of it needs a new proof. Its comment alone was
    changed since: compiled with -g:none it is the class that is proved."""
    frozen = "0865a8e6552d732eae2f498b256fda68b8290c9e397a0572f49b7925acdcefd2"
    assert hashlib.sha256((REPO / "src/Mask.java").read_bytes()).hexdigest() == frozen


def test_the_limit_of_a_text_is_the_one_that_the_database_tells():
    shift = int(re.search(r"static final int LIMIT = 1 << (\d+);", (REPO / "src/TraceText.java").read_text())[1])
    for said in (TABLES, (REPO / "docs/operations/job-details-fetcher.md").read_text(), (REPO / "docs/decisions/0013-the-text-of-the-traces.md").read_text()):
        assert f"{1 << shift:,} bytes" in said


def test_no_computing_element_is_named_twice():
    """The step adds the names that are not there, and would pass over a second name for one element without a word."""
    pairs = re.findall(r"^  \('([^']*)', '([^']*)'\)[,]?$", TABLES, re.MULTILINE)
    elements = [element for element, _ in pairs]
    assert len(pairs) == 68 and len(set(elements)) == len(elements)
    assert all(re.fullmatch(r"ALICE::[\w-]+::[\w-]+", element) and re.fullmatch(r"[\w-]+", name) for element, name in pairs)


def test_the_statuses_that_end_a_job_are_the_same_in_the_scripts_as_in_the_library():
    """scripts/sql/without-end.sql and queue-values.sql name them; the programs ask the library (JobStatus.finalStates).
    ERROR_* stands for all of its errors."""
    for name, errors in (("without-end.sql", r"NOT LIKE 'ERROR\_%'"), ("queue-values.sql", r"OR status LIKE 'ERROR\_%'")):
        script = (REPO / "scripts/sql" / name).read_text()
        named = set(re.findall(r"'([A-Z_]+)'", script))
        assert named == {"DONE", "DONE_WARN", "EXPIRED", "KILLED", "FAILED", "FAULTY", "INCORRECT"}, name
        assert errors in script, name


def test_the_tables_were_read_from_the_image_ours_is_made_of():
    base = re.search(r"^FROM (\S+) AS base$", (REPO / "Dockerfile").read_text(), re.MULTILINE)[1]
    assert re.search(r"^-- collector-image: (\S+)$", SCHEMA, re.MULTILINE)[1] == base, (
        "the collector image changed: read its CREATE TABLE statements again, update tests/collector_schema.sql, then the digest in it"
    )


def test_the_program_and_the_schema_have_the_same_ceilings():
    """The most the programs may ask: in a second, on average over a day, and over how many connections."""
    source = "".join((REPO / "src" / f).read_text() for f in ("Brake.java", "Jalien.java"))
    assert re.findall(r"int MOST_\w+ = (\d+);", source) == ["200", "120", "8"]
    fetcher = json.loads((CHART / "values.schema.json").read_text())["properties"]["fetcher"]["properties"]
    assert [fetcher[k]["maximum"] for k in ("maxRequestsPerSecond", "meanRequestsPerSecond", "maxConnections")] == [200, 120, 8]


#: the collector's classes; MonalisaSource has no exception to give
COLLECTORS = (
    "JobsCollector",
    "JobsWriter",
    "JobStatusTable",
    "JobInfo",
    "JobCounts",
    "JobCountsTable",
    "StatusStream",
    "CollectorMetrics",
    "CollectorPaths",
    "Changes",
    "MonalisaSource",
)


def test_no_line_of_a_log_gives_an_exception_as_it_is():
    """Its message can quote what was being read: a piece of a trace, with names and paths, or a whole row of the database.
    Log.sort, Log.said, Landing.said and Fetcher.said leave that out."""
    for name in ("Fetcher", "Rows", "Writer", "Landing", "Companions", "Texts", "Usage", "Work", "Learn", "Spans", "OtelSpans", *COLLECTORS):
        source = (REPO / f"src/{name}.java").read_text()
        for line in re.findall(r"(?:Log\.line|new Nothing)\((?:[^;]|;(?=[^\n]))*?\);", source):
            if line.startswith(('Log.line("cannot use %s, ending', 'Log.line("ending: %s", e.getMessage')):
                continue  # our own directory, and a setting: nothing of CERN's is in those
            assert not re.search(r"getMessage\(\)|\+ e\b|, (?:e|why)\)", line), f"{name}: {line}"
        assert "printStackTrace" not in source, name


def test_no_exception_of_the_collector_is_turned_into_words_but_by_its_sort_or_the_servers():
    """The collector's lines often carry their words in a variable, which the test above cannot see: so no message is taken
    at all, but what Log.said gives of the database. One line looks for a table's name in a message and logs nothing."""
    looks = 'String.valueOf(e.getMessage()).contains("job_info")'
    for name in COLLECTORS:
        source = (REPO / f"src/{name}.java").read_text().replace(looks, "")
        assert not re.search(r"getMessage|getLocalizedMessage|getStackTrace|printStackTrace|\be\.toString\(\)|\+ e\b|String\.valueOf\(e\)", source), name


def test_only_the_table_of_counts_writes_in_a_batch_and_it_gives_the_servers_answer():
    """What a batch of pgjdbc throws quotes the statement with its values."""
    for file in (REPO / "src").glob("*.java"):
        source = file.read_text()
        if "executeBatch" in source or "addBatch" in source:
            assert file.name == "JobCountsTable.java", file.name
            assert re.search(r"executeBatch\(\);\s*\} catch \(SQLException e\) \{[^}]*getNextException\(\)", source)


def test_the_tests_take_the_programs_that_the_repository_has():
    """Paths in the slow tests: a wrong one would show only after minutes, on GitHub."""
    for file in (REPO / "tests").glob("*.py"):
        for base, path in re.findall(r'(?:rig\.)?\b(REPO|CHART|HERE) / "([^"]+)"', file.read_text()):
            assert ({"REPO": REPO, "CHART": CHART, "HERE": REPO / "tests"}[base] / path).exists(), f"{file.name}: {path}"
