"""With a million jobs waiting, as in production on 2026-12-23, and after a day without CERN at five times that load: 4.6 million
jobs that lack everything, so each of them waits twice. To pass them all takes a while, every few seconds, and meanwhile the
questions have to go on: they stopped for up to a second each time. And they have to fit into the memory of the pod."""

from __future__ import annotations

import collections
import itertools
import json
import re
import threading
import time

import pytest
import rig
import world

RATE, CONNECTIONS = 120, 8
FASTER = 4  # the jobs are passed every 1.25 seconds
POD = (rig.CHART / "templates/fetcher.yaml").read_text()
HEAP = re.search(r"-Xmx\d+g", POD)[0]
#: of the pod's limit what is the fetcher's: the rest, 512 MiB, is for the program that makes a dictionary beside it (TextTool)
LIMIT_MB = int(re.search(r"^fetcher:.*?limits: \{memory: (\d+)Mi\}", (rig.CHART / "values.yaml").read_text(), re.S | re.M)[1]) - 512
TRACES_MB = int(re.search(r"sizeLimit: (\d+)Mi", POD)[1])


@pytest.mark.parametrize("millions, lacks", [(1, "i % 2 = 0, i % 2 = 1"), (4.6, "false, false")], ids=["a-million", "a-day-without-cern"])
def test_the_questions_go_on_with_millions_waiting(image, key, server, landing, tmp_path, millions, lacks):
    landing.execute(
        f"INSERT INTO job_info (job_id, site, jdl_set, trace_set, last_update) SELECT 3500000000 + i, 'Made-Up', {lacks}, "
        f"now() - interval '6 min' - random() * interval '22 hours' FROM generate_series(1, {int(millions * 1e6)}) i"
    )
    landing.execute("VACUUM ANALYZE job_info")
    stub = rig.Stub(image, key, world.make(1, time.time() - 3600, 1, (10, 20), troubles={}), tmp_path)
    stub.tell("everybody yes")
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", RATE, CONNECTIONS, FASTER, [HEAP])
    rig.wait_for(lambda: "at full speed" in fetcher.log.read_text(), 180)
    waiting = rig.wait_for(lambda: sum(n for name, n in fetcher.metrics().items() if "jobs_waiting" in name), 60)
    begin, cpu = time.time(), fetcher.cpu_seconds()
    time.sleep(30)
    end, cpu = time.time(), fetcher.cpu_seconds() - cpu
    memory = fetcher.most_memory_mb()
    fetcher.kill()
    at = [r.at for r in stub.requests() if begin <= r.at < end]
    stub.stop()
    gaps = [b - a for a, b in zip(at, at[1:])]
    pauses = [g for g in gaps if g > 0.1]
    rate, most = len(at) / (end - begin), RATE / 1.05
    print(
        f"{waiting / 1e6:.1f} million wait, {HEAP}: {rate:.1f} requests a second of {most:.1f}; {len(pauses)} pauses over 0.1 s, together {100 * sum(pauses) / (end - begin):.1f}% "
        f"of the time, the longest gap {1000 * max(gaps):.0f} ms; {cpu / (end - begin):.2f} CPUs, at most {memory} MB"
    )
    assert waiting > 0.98e6 * millions * (2 if lacks == "false, false" else 1)
    assert sum(pauses) < 0.03 * (end - begin)
    assert rate > 0.95 * most
    assert memory < 0.95 * (LIMIT_MB - TRACES_MB)


def test_the_look_for_rows_from_before_on_the_day_of_the_change(image, key, server, landing, tmp_path):
    """No index can serve the two looks for a trace to read again, as none may name last_update. On the day the columns are
    added no row has a note, so the look for the old rows joins everything with trace. 5 million jobs of five days; of every
    hundredth the trace ended an hour before the last report. Twice: without statistics of the new column, as right after
    ADD COLUMN, and with them. A portion may take 60 s (statement_timeout)."""
    landing.execute("ALTER TABLE job_info ALTER COLUMN trace_read_at SET STATISTICS 0")
    landing.execute(
        "INSERT INTO job_info (job_id, site, jdl_set, trace_set, status, last_update) SELECT 3500000000 + i, 'Made-Up', true, true, 'DONE', "
        "now() - interval '1 hour' - random() * interval '4 days' FROM generate_series(1, 5000000) i"
    )
    landing.execute(
        "INSERT INTO trace (job_id, host, finalTimestamp, lastStatusChangeTimestamp) SELECT job_id, 'made.example', ms, ms FROM (SELECT job_id, "
        "1000 * (extract(epoch FROM last_update::timestamptz)::bigint - CASE WHEN job_id % 100 = 0 THEN 3600 ELSE 60 END) ms FROM job_info) j"
    )
    for table in ("job_info", "trace"):
        landing.execute(f"VACUUM ANALYZE {table}")
    admin = server.connect("postgres", "postgres")
    admin.cursor().execute(f"ALTER DATABASE {landing.name} SET log_min_duration_statement = 0")
    admin.close()
    log = server.root / "log"

    def look(name: str) -> None:
        before = len(log.read_text())
        fetcher = rig.Fetcher(image, key, rig.free_port(), landing, tmp_path, name, 0, 0, 10)  # it looks, and asks nobody
        rig.wait_for(lambda: fetcher.metrics().get('job_details_jobs_waiting{kind="status",backlog="true"}') == 50_000, 240)
        assert fetcher.metrics()["job_details_looks_failed_total"] == 0
        fetcher.kill()
        lines = log.read_text()[before:].splitlines()
        for which in ("trace_read_at < last_update", "JOIN trace USING"):
            took = [float(found[1]) for line in lines if which in line and (found := re.search(r"duration: ([\d.]+) ms +execute", line))]
            print(f"{name}, the look with {which!r}: {len(took)} portions, together {sum(took) / 1000:.2f} s, the longest {max(took) / 1000:.2f} s")

    look("without statistics")
    landing.execute("ALTER TABLE job_info ALTER COLUMN trace_read_at SET STATISTICS -1")
    landing.execute("ANALYZE job_info")
    look("with statistics")


RUNNING_AT_ONCE, STARTS = 200_000, 50  # a second; and as many ends
MEASURE = 90  # seconds, after the brake has let it up to speed


class Arrivals(threading.Thread):
    """Every second the new collector's rows: jobs that have started and jobs that have ended, both silent since, so that
    what is measured is how long they wait from then on."""

    def __init__(self, landing, ended):
        super().__init__(daemon=True)
        self.landing, self.ended = landing, collections.deque(j.id for j in ended)
        self.at: dict[str, dict[int, float]] = {"started": {}, "ended": {}}  # when each was told
        self.stopped = False

    def run(self):
        conn = self.landing.connect()
        first, begin = 3_700_000_000, time.time()
        for second in itertools.count():
            time.sleep(max(0, begin + second - time.time()))
            if self.stopped or len(self.ended) < STARTS:
                return
            started = list(range(first, first + STARTS))
            first += STARTS
            ended = [self.ended.popleft() for _ in range(STARTS)]
            with conn.cursor() as cur:
                cur.execute("INSERT INTO job_info (job_id, last_update) SELECT unnest(%s), now() - interval '301 s'", (started,))
                cur.execute(
                    "INSERT INTO job_info (job_id, jdl_set, status, job_submit_timestamp, status_read_at, last_update) "
                    "SELECT unnest(%s), true, 'RUNNING', 1, now() - interval '30 min', now() - interval '301 s'",
                    (ended,),
                )
            now = time.time()
            self.at["started"].update(dict.fromkeys(started, now))
            self.at["ended"].update(dict.fromkeys(ended, now))


def test_with_as_many_running_as_we_plan_for_the_ended_are_asked_about_at_once(image, key, server, landing, tmp_path):
    """200,000 jobs run, and the stream has told nothing of them since they started. Each has been seen to run within the
    last hour, some 55 a second longer ago than that by and by. In real time."""
    landing.execute("ALTER TABLE job_info ALTER COLUMN site DROP NOT NULL")
    landing.execute(
        "INSERT INTO job_info (job_id, jdl_set, status, job_submit_timestamp, status_read_at, last_update) "
        "SELECT 3600000000 + i, true, 'RUNNING', 1, now() - random() * interval '1 hour', now() - interval '1 hour' - random() * interval '20 hours' "
        f"FROM generate_series(1, {RUNNING_AT_ONCE}) i"
    )
    landing.execute("VACUUM ANALYZE job_info")
    running = world.ran(world.FIRST_ID - 100, world.Run(end=int(time.time()) + 100_000))  # what the server says of everybody
    ended = [world.ran(world.FIRST_ID + i, world.Run(end=int(time.time()) - 3600)) for i in range(STARTS * 420)]
    stub = rig.Stub(image, key, [running, *ended], tmp_path)
    stub.tell("everybody yes")
    admin = server.connect("postgres", "postgres")
    admin.cursor().execute(f"ALTER DATABASE {landing.name} SET log_min_duration_statement = 0")
    admin.close()
    arrivals = Arrivals(landing, ended)
    arrivals.start()
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", RATE, CONNECTIONS, 1, [HEAP], running_ask=3600)
    rig.wait_for(lambda: "at full speed" in fetcher.log.read_text(), 300)
    time.sleep(15)
    log = server.root / "log"
    begin, cpu, logged = time.time(), fetcher.cpu_seconds(), len(log.read_text())
    time.sleep(MEASURE)
    end, cpu = time.time(), fetcher.cpu_seconds() - cpu
    lines = log.read_text()[logged:].splitlines()
    time.sleep(20)  # those told at the end of the window get their turn
    memory = fetcher.most_memory_mb()
    fetcher.kill()
    arrivals.stopped = True
    requests = stub.requests()
    stub.stop()

    def waited(which: str, kind: str) -> list[float]:
        """For those told in the window: seconds until the first question of this kind; infinite for none."""
        first: dict[int, float] = {}
        for r in requests:
            if r.kind == kind:
                for job in r.jobs:
                    first.setdefault(job, r.at)
        return sorted(first.get(job, float("inf")) - at for job, at in arrivals.at[which].items() if begin <= at < end)

    statuses = [r for r in requests if r.kind == "GetPS" and begin <= r.at < end]
    took = [float(found[1]) for line in lines if "trace_set IS FALSE AND last_update" in line and (found := re.search(r"duration: ([\d.]+) ms +execute", line))]
    result = {
        "jobs asked about their status a second": round(sum(len(r.jobs) for r in statuses) / MEASURE, 1),
        "status questions a second": round(len(statuses) / MEASURE, 2),
        "requests a second": round(sum(begin <= r.at < end for r in requests) / MEASURE, 1),
        "the database on the status look, share of the time": round(sum(took) / 1000 / MEASURE, 3),
        "CPUs, most MB": [round(cpu / MEASURE, 2), memory],
    }
    for which, kind in (("started", "GetPS"), ("ended", "GetPS"), ("ended", "GetTraceLog")):
        w = waited(which, kind)
        result[f"{which}: seconds to {kind}, at 50/99/100%"] = [round(w[int(len(w) * q)], 1) for q in (0.5, 0.99)] + [round(w[-1], 1)]
    print(json.dumps(result, indent=1))

    assert result["jobs asked about their status a second"] < 220, "a question for 500 goes every 2 s at most"
    assert waited("ended", "GetTraceLog")[-1] < 30 and waited("started", "GetPS")[-1] < 30
