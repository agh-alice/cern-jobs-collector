"""The collector as the tests run it: its own classes in the image's Java, with lines on its standard input where MonALISA
would be (java/CollectorFromLines.java), and a real PostgreSQL. All job numbers and host names are made up."""

from __future__ import annotations

import os
import random
import signal
import subprocess
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import NamedTuple

import rig

NAMES = {1: "INSERTING", 5: "WAITING", 6: "ASSIGNED", 7: "STARTED", 10: "RUNNING", 11: "SAVING", 15: "DONE", -3: "ERROR_E", -15: "ZOMBIE"}
LIFE = (1, 5, 6, 7, 10, 11, 15)
ROWS = "SELECT job_id, status, (extract(epoch FROM status_time) * 1000)::bigint, host FROM job_status_changes"


class Change(NamedTuple):
    job: int
    status: int
    ms: int
    node: str = "wn1.example"

    def line(self) -> str:
        return f"{self.ms}\t{self.node}\tjobID={self.job}\tstatusID={self.status}"

    def halves(self) -> list[str]:
        """As the history has them."""
        return [f"{self.ms}\t{self.node}\tjobID={self.job}", f"{self.ms}\t{self.node}\tstatusID={self.status}"]

    def row(self) -> tuple:
        return (self.job, NAMES[self.status], self.ms, None if self.node in ("NO_SITE", "") else self.node)


def now_ms() -> int:
    return int(time.time() * 1000)


def lives(jobs: int, first_job: int = 7_000_000, begin: int | None = None) -> list[Change]:
    """The lives of so many jobs, one change a millisecond, the oldest first."""
    begin = now_ms() - jobs * len(LIFE) - 1000 if begin is None else begin
    changes = []
    for step, status in enumerate(LIFE):
        for i in range(jobs):
            node = "NO_SITE" if status in (1, 5) else f"wn{i % 50}.example"
            changes.append(Change(first_job + i, status, begin + step * jobs + i, node))
    return changes


def shuffled(things, seed: int) -> list:
    things = list(things)
    random.Random(seed).shuffle(things)
    return things


def rows(db) -> set[tuple]:
    found = db.rows(ROWS)
    assert len(found) == len(set(found)), "a row twice"
    return set(found)


def has_table(db) -> bool:
    return db.rows("SELECT to_regclass('job_status_changes') IS NOT NULL")[0][0]


def wait_rows(db, changes, seconds: float) -> None:
    """Until the table has exactly these; says what is missing and what is too much if it never does."""
    expected = {c.row() for c in changes}
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        if has_table(db) and rows(db) == expected:
            return
        time.sleep(0.2)
    found = rows(db)
    raise AssertionError(f"of {len(expected)} rows {len(expected - found)} are missing and {len(found - expected)} are not expected: {sorted(found - expected)[:5]}")


class Collector:
    def __init__(
        self,
        image: rig.Image,
        db,
        work: Path,
        name: str = "collector",
        env: dict | None = None,
        faster: float = 1,
        heap: str = "600m",
        main: str = "CollectorFromLines",
        options=(),
    ):
        self.state = work / f"{name}-state"
        self.state.mkdir(exist_ok=True)
        self.metrics_port = rig.free_port()
        self.log = work / f"{name}.log"
        settings = {
            "PATH": os.environ["PATH"], "STATE_DIR": str(self.state), "METRICS_PORT": str(self.metrics_port), "POSTGRES_HOST": "127.0.0.1",
            "POSTGRES_PORT": str(db.server.port), "POSTGRES_DB": db.name, "POSTGRES_USER": "mon_user", "POSTGRES_PASSWORD": "unused", **(env or {}),
        }  # fmt: skip
        options = [f"-Xmx{heap}", f"-Dfetcher.faster={faster}", f"-Djava.io.tmpdir={self.state}", *options]
        with self.log.open("a") as log:
            self.process = image.java(main, options=options, env=settings, stdin=subprocess.PIPE, stdout=log, stderr=log, text=True)

    def send(self, lines) -> None:
        self.process.stdin.write("".join(line + "\n" for line in lines))
        self.process.stdin.flush()

    def tell(self, changes) -> None:
        self.send(c.line() for c in changes)

    def status(self, page: str) -> int:
        try:
            with self._open(page) as answer:
                return answer.status
        except urllib.error.HTTPError as e:
            return e.code
        except OSError:
            return 0

    def page(self, name: str) -> str:
        with self._open(name) as answer:
            return answer.read().decode()

    def _open(self, name: str):
        return urllib.request.build_opener(urllib.request.ProxyHandler({})).open(f"http://127.0.0.1:{self.metrics_port}/{name}", timeout=5)

    def metrics(self) -> dict[str, float]:
        lines = (line.rsplit(" ", 1) for line in self.page("metrics").splitlines() if not line.startswith("#"))
        return {name.removeprefix("jobs_collector_"): float(value) for name, value in lines}

    def total(self, family: str) -> float:
        return sum(value for name, value in self.metrics().items() if name.startswith(family + "{"))

    def wait_up(self, db) -> None:
        """Until it serves its pages and has made its table."""
        rig.wait_for(lambda: self.process.poll() is None and self.status("healthz") == 200 and has_table(db), 30, 0.05)

    def terminate(self, seconds: float = 30) -> int:
        self.process.send_signal(signal.SIGTERM)
        return self.process.wait(seconds)

    def kill(self) -> None:
        self.process.kill()
        self.process.wait()
