"""The paths (docs/decisions/0014): what a span may say, who may know OpenTelemetry, and that its libraries are pinned."""

from __future__ import annotations

import re
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
SPANS = (REPO / "src/Spans.java").read_text()

#: the only attributes a span may have. A new one is a decision: the repository is public and a path is read by more people
#: than the rows. Never a text, a description, a user, a path, a file name or a message.
ALLOWED = {
    "alice.question.kind", "alice.question.jobs", "alice.question.attempt", "alice.question.reread", "alice.question.backlog",
    "alice.question.waited_seconds", "alice.question.result", "alice.question.in_vain", "alice.question.given_up", "alice.job.id",
    "alice.job.ids", "alice.computing_element", "alice.answer.bytes", "alice.answer.listed", "alice.answer.not_listed",
    "alice.text.plain_bytes", "alice.text.packed_bytes", "alice.text.dictionary", "alice.text.masked", "alice.text.withheld",
    "alice.write.answers", "alice.write.jobs", "alice.write.rows", "alice.write.dropped", "alice.write.refused",
    "alice.write.attempts", "alice.write.waited_seconds", "alice.look", "alice.look.jobs", "rpc.system.name", "rpc.method",
    "server.address", "server.port", "network.peer.address", "db.system.name", "db.collection.name", "db.response.status_code",
    "error.type",
}  # fmt: skip


def test_a_span_says_only_what_is_on_this_list():
    keys = re.search(r"enum Key \{(.*?);\n", SPANS, re.DOTALL)[1]
    assert set(re.findall(r'\w+\("([^"]+)"\)', keys)) == ALLOWED


def test_only_one_class_knows_opentelemetry():
    """Where paths are off, none of it is loaded."""
    knows = {path.name for path in (REPO / "src").glob("*.java") if "io.opentelemetry" in re.sub(r"/\*.*?\*/|//[^\n]*", "", path.read_text(), flags=re.DOTALL)}
    assert knows == {"OtelSpans.java"}


def test_no_span_gets_the_message_of_an_exception():
    for name in ("Spans", "OtelSpans"):
        source = (REPO / f"src/{name}.java").read_text()
        assert not re.search(r"recordException|getMessage|getLocalizedMessage|printStackTrace|getStackTrace", source), name


def test_every_library_of_the_image_is_pinned_by_its_checksum():
    dockerfile = (REPO / "Dockerfile").read_text()
    fetched = re.findall(r"^ADD (--checksum=\S+) \\\n +(https?://\S+)", dockerfile, re.MULTILINE)
    assert len(fetched) == 14 and all("--checksum=sha256:" in options for options, _ in fetched)
    assert {url.rsplit("/", 2)[1] for _, url in fetched} == {"1.69.1"}, "one version of all of them"


def test_the_libraries_are_on_the_class_path_wherever_the_fetcher_is_started():
    """The chart, the test of the image, and the program that compiles it."""
    for file in ("charts/cern-jobs-collector/templates/fetcher.yaml", "tests/image_starts.sh"):
        assert ":otel/*" in (REPO / file).read_text(), file
    assert "lib/*:/otel/*" in (REPO / "Dockerfile").read_text()
