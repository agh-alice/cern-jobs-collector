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
    "server.address", "server.port", "network.peer.address", "peer.service", "db.system.name", "db.namespace", "db.collection.name", "db.response.status_code",
    "error.type",
    # the collector's: batches of messages by OpenTelemetry's names, and counts of what has become of the changes
    "messaging.system.name", "messaging.operation.name", "messaging.operation.type", "messaging.destination.name",
    "messaging.batch.message_count", "alice.changes.waiting", "alice.changes.oldest_age_seconds",
    "alice.changes.newest_age_seconds", "alice.changes.oldest_waited_seconds", "alice.changes.newest_waited_seconds",
    "alice.write.repeated", "alice.job_info.rows", "alice.job_info.owed", "alice.silence.seconds", "alice.silence.deaf",
    "alice.gap.seconds", "alice.changes.lost", "alice.changes.dropped", "alice.past.joined", "alice.past.ambiguous",
    "alice.refused.reason", "alice.refused.count", "alice.partitions.dropped",
}  # fmt: skip


def test_a_span_says_only_what_is_on_this_list():
    keys = re.search(r"enum Key \{(.*?);\n", SPANS, re.DOTALL)[1]
    assert set(re.findall(r'\w+\("([^"]+)"\)', keys)) == ALLOWED


def test_only_one_class_knows_opentelemetry():
    """Where paths are off, none of it is loaded."""
    # the name of its logger, in the settings that MonALISA's library reads: a name in a text loads nothing
    logger = '"io.opentelemetry.level = OFF",'
    code = {path.name: re.sub(r"/\*.*?\*/|//[^\n]*", "", path.read_text().replace(logger, ""), flags=re.DOTALL) for path in (REPO / "src").glob("*.java")}
    knows = {name for name, source in code.items() if "io.opentelemetry" in source}
    assert knows == {"OtelSpans.java"}


def test_no_span_gets_the_message_of_an_exception():
    for name in ("Spans", "OtelSpans"):
        source = (REPO / f"src/{name}.java").read_text()
        assert not re.search(r"recordException|getMessage|getLocalizedMessage|printStackTrace|getStackTrace", source), name


def test_every_library_of_the_image_is_pinned_by_its_checksum():
    dockerfile = (REPO / "Dockerfile").read_text()
    fetched = re.findall(r"^ADD (--checksum=\S+) \\\n +(https://repo1\S+)", dockerfile, re.MULTILINE)
    assert len(fetched) == 14 and all("--checksum=sha256:" in options for options, _ in fetched)
    assert {url.rsplit("/", 2)[1] for _, url in fetched} == {"1.69.1"}, "one version of all of them"


def test_the_libraries_are_on_the_class_path_wherever_a_program_is_started():
    """The chart, the tests of the images, and the program that compiles them."""
    charted = ("fetcher.yaml", "collector.yaml")
    for file in (*(f"charts/cern-jobs-collector/templates/{name}" for name in charted), "tests/image_starts.sh", "tests/collector_image_starts.sh"):
        assert ":otel/*" in (REPO / file).read_text(), file
    dockerfile = (REPO / "Dockerfile").read_text()
    assert "lib/*:/otel/*" in dockerfile
    collectors = dockerfile.split(" AS collector\n")[1].split("\nFROM ")[0]
    assert "COPY --from=build /otel otel/" in collectors, "the collector's own image has them, too"
