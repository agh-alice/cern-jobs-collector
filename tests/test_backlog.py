"""With a million jobs waiting, as in production on 2026-12-23, and after a day without CERN at five times that load: 4.6 million
jobs that lack everything, so each of them waits twice. To pass them all takes a while, every few seconds, and meanwhile the
questions have to go on: they stopped for up to a second each time. And they have to fit into the memory of the pod."""

from __future__ import annotations

import re
import time

import pytest
import rig
import world

RATE, CONNECTIONS = 120, 8
FASTER = 4  # the jobs are passed every 1.25 seconds
POD = (rig.CHART / "templates/fetcher.yaml").read_text()
HEAP = re.search(r"-Xmx\d+g", POD)[0]
LIMIT_MB = 1024 * int(re.search(r"^fetcher:.*?limits: \{memory: (\d+)Gi\}", (rig.CHART / "values.yaml").read_text(), re.S | re.M)[1])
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
        rig.wait_for(lambda: fetcher.metrics().get('job_details_jobs_waiting{kind="trace",backlog="true"}') == 50_000, 240)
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
