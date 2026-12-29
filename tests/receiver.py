"""A receiver of paths of our own: OTLP over HTTP, as the collector of the stack takes them (docs/decisions/0014). On 127.0.0.1.

It keeps what comes as bytes and reads it only when asked, so that it takes little from what a test measures."""

from __future__ import annotations

import collections
import contextlib
import dataclasses
import http.server
import threading
import time

from opentelemetry.proto.collector.trace.v1 import trace_service_pb2
from opentelemetry.proto.trace.v1 import trace_pb2

ERROR = trace_pb2.Status.STATUS_CODE_ERROR
#: how long a slow receiver waits before it answers
SLOW = 30
#: the body of one that floods
FLOOD = 100 * 1024 * 1024


@dataclasses.dataclass
class Span:
    trace: bytes
    id: bytes
    parent: bytes  # b"" for a root
    name: str
    attributes: dict
    status: int
    description: str
    links: list[tuple[bytes, bytes]]  # (trace, span)
    events: list[str]
    start_ns: int  # nanoseconds since 1970, as sent: a float would lose the last of them
    end_ns: int
    kind: int = 0  # OTLP's number of it

    @property
    def start(self) -> float:
        return self.start_ns / 1e9

    @property
    def end(self) -> float:
        return self.end_ns / 1e9

    @property
    def seconds(self) -> float:
        return (self.end_ns - self.start_ns) / 1e9

    @property
    def failed(self) -> str | None:
        """The sort of its error, or None."""
        return self.attributes.get("error.type") if self.status == ERROR else None


def value(v):
    kind = v.WhichOneof("value")
    if kind == "array_value":
        return [value(x) for x in v.array_value.values]
    return getattr(v, kind) if kind else None


def attributes(pairs) -> dict:
    return {pair.key: value(pair.value) for pair in pairs}


class Receiver:
    """mode: "take" answers as a receiver does; "refuse" says 503, which the exporter tries again; "slow" answers after SLOW
    seconds; "hangup" closes the connection without an answer; "stall" sends the head of an answer and then nothing, until
    release(); "flood" answers with FLOOD bytes. Only one that takes them keeps what came."""

    def __init__(self, mode: str = "take"):
        self.mode = mode
        self.bodies: list[bytes] = []
        self.asked = 0
        self.stalled = 0  # connections that wait for the rest of an answer now
        self.most_stalled = 0
        self.flooded: list[int] = []  # how much of each flood could be written
        self.released = threading.Event()
        receiver = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                receiver.asked += 1
                if receiver.mode == "hangup":
                    self.close_connection = True
                    return
                if receiver.mode == "slow":
                    time.sleep(SLOW)
                if receiver.mode == "stall":
                    self.stall()
                    return
                if receiver.mode == "flood":
                    self.flood()
                    return
                status = 503 if receiver.mode == "refuse" else 200
                if receiver.mode == "take" and self.path == "/v1/traces":
                    receiver.bodies.append(body)
                self.send_response(status)
                self.send_header("Content-Type", "application/x-protobuf")
                self.send_header("Content-Length", "0")  # an empty ExportTraceServiceResponse
                self.end_headers()

            def head(self, length: int) -> None:
                self.send_response(200)
                self.send_header("Content-Type", "application/x-protobuf")
                self.send_header("Content-Length", str(length))
                self.end_headers()

            def stall(self) -> None:
                self.head(1000)
                receiver.stalled += 1
                receiver.most_stalled = max(receiver.most_stalled, receiver.stalled)
                receiver.released.wait(120)
                receiver.stalled -= 1
                self.close_connection = True

            def flood(self) -> None:
                self.head(FLOOD)
                written = 0
                with contextlib.suppress(OSError):  # the other side hangs up
                    while written < FLOOD:
                        self.wfile.write(b"x" * 65536)
                        written += 65536
                receiver.flooded.append(written)
                self.close_connection = True

            def log_message(self, *args):
                pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.endpoint = f"http://127.0.0.1:{self.server.server_address[1]}"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def release(self) -> None:
        """As a receiver that starts again: what hangs is closed."""
        self.released.set()

    def stop(self) -> None:
        self.release()
        self.server.shutdown()
        self.server.server_close()

    def bytes(self) -> int:
        return sum(len(body) for body in self.bodies)

    def raw(self):
        """The spans as they came."""
        for body in list(self.bodies):
            for resource in trace_service_pb2.ExportTraceServiceRequest.FromString(body).resource_spans:
                for scope in resource.scope_spans:
                    yield from scope.spans

    def spans(self, traces: set[bytes] | None = None) -> list[Span]:
        """All of them, or those of these traces."""
        return [
            Span(
                s.trace_id,
                s.span_id,
                s.parent_span_id,
                s.name,
                attributes(s.attributes),
                s.status.code,
                s.status.message,
                [(link.trace_id, link.span_id) for link in s.links],
                [event.name for event in s.events],
                s.start_time_unix_nano,
                s.end_time_unix_nano,
                s.kind,
            )
            for s in self.raw()
            if traces is None or s.trace_id in traces
        ]

    def about(self, jobs: list[int]) -> list[Span]:
        """The paths of the questions about these jobs, without reading all the others."""
        wanted = set(jobs)
        traces = set()
        for s in self.raw():
            if s.name.startswith("question "):
                about = attributes(s.attributes)
                if about.get("alice.job.id") in wanted or wanted.intersection(about.get("alice.job.ids", [])):
                    traces.add(s.trace_id)
        return self.spans(traces)

    def resources(self) -> list[dict]:
        return [attributes(r.resource.attributes) for body in list(self.bodies) for r in trace_service_pb2.ExportTraceServiceRequest.FromString(body).resource_spans]


def paths(spans: list[Span]) -> dict[bytes, list[Span]]:
    """By their trace, each root first."""
    found: dict[bytes, list[Span]] = collections.defaultdict(list)
    for span in spans:
        found[span.trace].append(span)
    for spans_of_one in found.values():
        spans_of_one.sort(key=lambda s: (s.parent != b"", s.start))
    return found


def questions(spans: list[Span], job: int) -> list[list[Span]]:
    """The paths of the questions about this job, in the order of their start."""
    found = [
        path
        for path in paths(spans).values()
        if path[0].parent == b"" and path[0].name.startswith("question ") and (path[0].attributes.get("alice.job.id") == job or job in path[0].attributes.get("alice.job.ids", []))
    ]
    return sorted(found, key=lambda path: path[0].start)


def where_the_time_went(spans: list[Span], jobs: list[int], last_report: dict[int, float]) -> dict:
    """Of these jobs' questions for the trace: how long after the last report they began, and how long each part took."""
    asked_after, parts, results = [], collections.defaultdict(list), collections.Counter()
    missing = 0
    for job in jobs:
        traces = [path for path in questions(spans, job) if path[0].name == "question trace"]
        missing += not traces
        for path in traces:
            asked_after.append(path[0].start - last_report[job])
            results[path[0].failed or path[0].attributes.get("alice.question.result", "no result")] += 1
            for span in path:
                parts[span.name].append(span.seconds)

    def middle(values):
        values = sorted(values)
        return [round(values[len(values) // 2], 2), round(values[-1], 2)] if values else None

    return {
        "jobs without a path of a question for their trace": missing,
        "questions for the trace, by what came of them": dict(results),
        "seconds from the last report to the question [median, most]": middle(asked_after),
        "seconds of each part [median, most]": {name: middle(seconds) for name, seconds in sorted(parts.items())},
    }
