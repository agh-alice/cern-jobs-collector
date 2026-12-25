"""What is written down in two places and has to be the same in both.

The pipeline behind the database was once built against tables made by hand, more forgiving than the collector's, and it
could not load a single real row. tests/collector_schema.sql is what the collector really creates."""

from __future__ import annotations

import json
import re
from pathlib import Path

import yaml

REPO = Path(__file__).resolve().parents[2]
CHART = REPO / "charts/cern-jobs-collector"
SCHEMA = (REPO / "tests/collector_schema.sql").read_text()
COLLECTOR = (CHART / "templates/mlclient.yaml").read_text()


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


def test_the_tables_were_read_from_the_image_ours_is_made_of():
    base = re.search(r"^FROM (\S+) AS base$", (REPO / "Dockerfile").read_text(), re.MULTILINE)[1]
    assert re.search(r"^-- collector-image: (\S+)$", SCHEMA, re.MULTILINE)[1] == base, (
        "the collector image changed: read its CREATE TABLE statements again, update tests/collector_schema.sql, then the digest in it"
    )
    assert yaml.safe_load((CHART / "values.yaml").read_text())["images"]["mlclient"] == base


def test_the_program_and_the_schema_have_the_same_ceilings():
    """The most CERN has been told of."""
    source = "".join((REPO / "src" / f).read_text() for f in ("Brake.java", "Jalien.java"))
    assert re.findall(r"int MOST_\w+ = (\d+);", source) == ["120", "8"]
    fetcher = json.loads((CHART / "values.schema.json").read_text())["properties"]["fetcher"]["properties"]
    assert [fetcher[k]["maximum"] for k in ("maxRequestsPerSecond", "maxConnections")] == [120, 8]


def test_the_tests_take_the_programs_that_the_repository_has():
    """Paths in the slow tests: a wrong one would show only after minutes, on GitHub."""
    for file in (REPO / "tests").glob("*.py"):
        for base, path in re.findall(r'(?:rig\.)?\b(REPO|CHART|HERE) / "([^"]+)"', file.read_text()):
            assert ({"REPO": REPO, "CHART": CHART, "HERE": REPO / "tests"}[base] / path).exists(), f"{file.name}: {path}"
