"""The acceptance test: a day's troubles in five minutes, at five times the load of generation 1.

40 new jobs a second for 150 seconds, a server 45 ms away, and one trouble after the other. All waiting times are six
times shorter than in reality (`FASTER`), so the seven minutes a job may take are 70 seconds here. Rates are not
scaled: the limit is the one planned for that load.

Once with the jobs recorded as MLClient does, which hears of a running job every two minutes, and once by the new
collector, which hears only when a job's status changes.
"""

from __future__ import annotations

import collections
import contextlib
import json
import os
import threading
import time

import collector_rig
import psycopg2
import pytest
import receiver
import rig
import world

FASTER = 6
RATE, CONNECTIONS = 120, 8
PER_SECOND, SECONDS = 40, 150
REPORT_EVERY = 120 / FASTER  # a running job is heard of every two minutes
ALLOWED = 7 * 60 / FASTER
WRITE = 0.05  # what a write to the database takes, not scaled either
NUMBERS = {"DONE": 15, "DONE_WARN": 16, "ERROR_E": -3, "ERROR_V": -10, "EXPIRED": -12, "KILLED": -14}  # CERN's, of the statuses


class Collector(threading.Thread):
    """Records the jobs as the collector does: one upsert per report. Notes which reports the database has taken."""

    def __init__(self, landing, jobs):
        super().__init__(daemon=True)
        self.landing = landing
        self.due = collections.deque(sorted((t, j.id) for j in jobs for t in j.reports(REPORT_EVERY)))
        self.last_report: dict[int, float] = {}
        self.problem = None

    def run(self):
        conn = None
        while self.due:
            now = time.time()
            batch = []
            while self.due and self.due[0][0] <= now:
                batch.append(self.due.popleft())
            while batch:
                try:
                    conn = conn or self.landing.connect()
                    conn.cursor().execute(
                        "INSERT INTO job_info (job_id, site) SELECT DISTINCT unnest(%s), 'Made-Up' ON CONFLICT (job_id) DO UPDATE SET last_update = now()",
                        ([job for _, job in batch],),
                    )
                    self.last_report.update({job: time.time() for _, job in batch})
                    batch = []
                except psycopg2.Error:
                    with contextlib.suppress(Exception):
                        conn.close()
                    conn = None
                    time.sleep(0.2)
            time.sleep(0.1)


def changes(job: world.Job) -> list[tuple[float, int, int]]:
    """What the stream tells of a job: (when, job, status). Assigned, started, running; saving and its end; and so again."""
    runs = [(job.start, job.end, "ERROR_E" if job.second_run else job.status)] + ([(*job.second_run, "DONE")] if job.second_run else [])
    told = []
    for start, end, last in runs:
        told += [(start, job.id, 6), (start + 0.001, job.id, 7), (start + 0.002, job.id, 10), (end, job.id, 11), (end + 0.001, job.id, NUMBERS[last])]
    return told


class Stream(threading.Thread):
    """Records the jobs as the new collector does: it is the program itself, told each change when it happens."""

    def __init__(self, image, landing, work, jobs):
        super().__init__(daemon=True)
        env = {"JOB_INFO": "on", "SILENCE_SECONDS": "86400"}
        self.program = collector_rig.Collector(image, landing, work, env=env, faster=FASTER)
        self.program.wait_up(landing)
        self.due = collections.deque(sorted(change for j in jobs for change in changes(j)))
        self.last_report: dict[int, float] = {}
        self.stopped = False

    def stop(self) -> None:
        """Tells nothing more, and ends the program, which has had to write job_info without a failure all the while."""
        self.stopped = True
        self.join()
        assert self.program.metrics()["job_info_writes_failed_total"] == 0, self.program.log.read_text()
        self.program.kill()

    def run(self):
        while self.due and not self.stopped:
            now = time.time()
            batch = []
            while self.due and self.due[0][0] <= now:
                batch.append(self.due.popleft())
            if batch:
                self.program.tell(collector_rig.Change(job, status, int(at * 1000)) for at, job, status in batch)
                self.last_report.update({job: time.time() for _, job, _ in batch})
            time.sleep(0.1)


def about_the_late(late, requests, watch, last_report, begin, paths) -> dict:
    """Where the time of the jobs went that were not complete in time, so that a run that fails says more than a share: by
    what reached the server, and by the fetchers' paths (docs/decisions/0014)."""
    complete = watch.complete
    first: dict[tuple[str, int], float] = {}
    traces: dict[int, list[float]] = collections.defaultdict(list)  # when each was asked for its trace
    asked_before = set()  # about its status, before its last report: seen to run
    wanted = {j.id for j in late}
    for r in requests:
        for job in wanted.intersection(r.jobs):
            if r.at > last_report[job]:
                first.setdefault((r.kind, job), r.at - last_report[job])
                if r.kind == "GetTraceLog":
                    traces[job].append(r.at)
            elif r.kind == "GetPS":
                asked_before.add(job)

    def middle(values) -> float | None:
        values = sorted(values)
        return round(values[len(values) // 2], 1) if values else None

    return {
        "jobs": len(late),
        "by the second of their last report": dict(sorted(collections.Counter(int(last_report[j.id] - begin) // 10 * 10 for j in late).items())),
        "asked about their status before their last report": len(asked_before),
        "never asked about their status afterwards": sum(("GetPS", j.id) not in first for j in late),
        "median seconds from their last report to GetPS, GetTraceLog, complete": [
            middle(first[kind, j.id] for j in late if (kind, j.id) in first) for kind in ("GetPS", "GetTraceLog")
        ]
        + [middle(complete[j.id] - last_report[j.id] for j in late if j.id in complete)],
        # asked again and again: the answers were of no use, or lost; asked once and long ago: they waited to be written
        "questions for the trace, by how many jobs": dict(sorted(collections.Counter(len(traces[j.id]) for j in late).items())),
        "median seconds from the last question for the trace to complete": middle(complete[j.id] - max(traces[j.id]) for j in late if traces[j.id] and j.id in complete),
        "what came last, by how many jobs": dict(collections.Counter(max(watch.since[j.id], key=watch.since[j.id].get) for j in late if j.id in complete)),
        "asked for the description, by the second": dict(
            sorted(collections.Counter(int(r.at - begin) // 10 * 10 for r in requests if r.kind == "GetJDL" for _ in wanted.intersection(r.jobs)).items())
        ),
        "complete, by the second": dict(sorted(collections.Counter(int(complete[j.id] - begin) // 10 * 10 for j in late if j.id in complete).items())),
        "by the paths of their questions": receiver.where_the_time_went(paths.about([j.id for j in late]), [j.id for j in late], last_report) if late else None,
    }


def asked_from_the_backlog(paths, kind: str) -> set[int]:
    """The jobs that a question of this kind was asked about from the backlog, by the fetchers' own paths."""
    jobs = set()
    for path in receiver.paths(paths.spans()).values():
        root = path[0]
        if root.parent == b"" and root.name == f"question {kind}" and root.attributes.get("alice.question.backlog"):
            jobs.update([root.attributes["alice.job.id"]] if "alice.job.id" in root.attributes else root.attributes.get("alice.job.ids", []))
    return jobs


class Watch(threading.Thread):
    """Notes when each job was first seen with all its details, by asking the database, not the fetcher."""

    PARTS = ("description", "trace", "final status")
    HAS = "SELECT job_id, jdl_set IS TRUE, trace_set IS TRUE, (status IN ('DONE', 'DONE_WARN', 'ERROR_E', 'ERROR_V', 'EXPIRED', 'KILLED')) IS TRUE FROM job_info"

    def __init__(self, landing):
        super().__init__(daemon=True)
        self.landing = landing
        self.complete: dict[int, float] = {}
        self.since: dict[int, dict[str, float]] = collections.defaultdict(dict)  # each part: since when it is there without a break
        self.stopped = False

    def run(self):
        conn = None
        while not self.stopped:
            with contextlib.suppress(psycopg2.Error):
                conn = conn if conn and not conn.closed else self.landing.connect()
                cur = conn.cursor()
                cur.execute(self.HAS)
                now = time.time()
                for job, *has in cur.fetchall():
                    if job in self.complete:
                        continue
                    for part, there in zip(self.PARTS, has, strict=True):
                        if there:
                            self.since[job].setdefault(part, now)
                        else:
                            self.since[job].pop(part, None)  # not yet, or gone with a failover
                    if all(has):
                        self.complete[job] = now
            time.sleep(0.5)


@pytest.mark.parametrize("recorded_by", ["mlclient", "stream"])
def test_acceptance(image, key, server, landing, tmp_path, recorded_by):
    begin = time.time() + 6
    jobs = world.make(PER_SECOND * SECONDS, begin, PER_SECOND, (20, 60), again_after=20)
    stub = rig.Stub(image, key, jobs, tmp_path)
    rig.name_the_made_up_element(landing)
    collector = Collector(landing, jobs) if recorded_by == "mlclient" else Stream(image, landing, tmp_path, jobs)
    watch = Watch(landing)
    road = rig.SlowRoad(server, WRITE)
    paths = receiver.Receiver()
    otel = {"OTEL_EXPORTER_OTLP_ENDPOINT": paths.endpoint, "OTEL_TRACES_SAMPLER": "parentbased_always_on"}

    def fetcher(name):
        ask = 3600 if recorded_by == "stream" else None  # as the chart does where MLClient is off
        return rig.Fetcher(image, key, stub.port, landing, tmp_path, name, RATE, CONNECTIONS, FASTER, road=road, running_ask=ask, otel=otel)

    events = []

    def at(second, what):
        time.sleep(max(0, begin + second - time.time()))
        events.append((second, what))

    one = fetcher("one")
    collector.start()
    watch.start()
    at(10, "a second fetcher, with the same limit")
    two = fetcher("two")
    at(45, "answers take five times as long")
    stub.tell("delay 225")
    at(53, "and are fast again")
    stub.tell("delay 45")
    at(65, "all connections break, and for five seconds every tenth question breaks one")
    stub.tell("breaks 0.1")
    stub.tell("drop")
    at(70, "no more breaks")
    stub.tell("breaks 0")
    at(80, "every twentieth answer is an error")
    stub.tell("errors 0.05")
    at(85, "no more errors")
    stub.tell("errors 0")
    at(95, "the first fetcher is killed; the second takes over")
    one.kill()
    at(98, "the first is started again")
    one = fetcher("one")
    at(110, "and killed again, so that the other one has to cope alone")
    one.kill()
    at(122, "the database fails over to a replica that lacks the last moments")
    server.copy_to_replica()
    server.fail_over()
    landing.close()
    at(140, "CERN takes no connections and drops those it has")
    stub.tell("refuse yes")
    stub.tell("drop")
    at(145, "CERN is back")
    stub.tell("refuse no")
    at(155, "40 seconds of measuring what it needs")
    cpu = two.cpu_seconds()
    at(195, "measured")
    cpu = (two.cpu_seconds() - cpu) / 40

    fine = [j for j in jobs if j.trouble not in world.HOPELESS and j.trouble != "again"]
    last = max(j.reports(REPORT_EVERY)[-1] for j in jobs)
    at(last - begin + ALLOWED + 10, "the end")
    finished = time.time()
    watch.stopped = True
    metrics = two.metrics()
    memory = two.most_memory_mb()
    two.kill()
    ours = rig.rows(landing)
    time.sleep(1)
    requests = stub.requests()
    if recorded_by == "stream":
        collector.stop()

    # --- the measurements, before anything can fail
    recorded = [j for j in fine if j.id in ours["job_info"]]
    waited = sorted(watch.complete.get(j.id, float("inf")) - collector.last_report[j.id] for j in recorded)
    share = sum(w <= ALLOWED for w in waited) / len(waited)
    # What the first look after a takeover finds without a description is backlog, and comes after all fresh work: "jobs that have
    # just ended come first, then new ones, then the backlog" (docs/operations/job-details-fetcher.md). Three takeovers within
    # half a minute, at the limit, make some hundred of them now and then. So they have a time of their own.
    behind = asked_from_the_backlog(paths, "jdl")
    fresh, late_by_design = [], []
    for j in recorded:
        (late_by_design if j.id in behind else fresh).append(watch.complete.get(j.id, float("inf")) - collector.last_report[j.id])
    share_of_fresh = sum(w <= ALLOWED for w in fresh) / len(fresh)
    asks = collections.Counter((r.kind, job) for r in requests for job in r.jobs)
    questions = collections.Counter(r.kind for r in requests)
    open_at_once = stub.most_connections()
    result = {
        "jobs": len(jobs),
        "not recorded, lost in the failover before their next report": len(fine) - len(recorded),
        "complete in time": round(100 * share, 2),
        "complete in time, of those whose description was no backlog": round(100 * share_of_fresh, 2),
        "description from the backlog, and the longest until one was complete": [len(late_by_design), round(max(late_by_design, default=0), 1)],
        "real minutes after the last report, at 50/90/99/99.9%": [round(waited[int(len(waited) * q)] * FASTER / 60, 1) for q in (0.5, 0.9, 0.99, 0.999)],
        "limit": RATE,
        "most requests in any second": rig.busiest([r.at for r in requests]),
        "most connections": open_at_once,
        "requests": dict(questions),
        "requests per job": round(len(requests) / len(jobs), 2),
        "most questions about one job": {k: max(n for (kind, _), n in asks.items() if kind == k) for k in ("GetJDL", "GetTraceLog", "GetPS")},
        "asked again for a JDL or trace": sum(n - 1 for (kind, job), n in asks.items() if kind != "GetPS" and n > 1),
        "CPUs in use, most memory in MB (heap limit 1 GB)": [round(cpu, 2), memory],
        "events": events,
        "not complete in time": about_the_late(
            [j for j in recorded if watch.complete.get(j.id, float("inf")) - collector.last_report[j.id] > ALLOWED],
            requests,
            watch,
            collector.last_report,
            begin,
            paths,
        ),
    }
    print(json.dumps(result, indent=1))
    if os.environ.get("RESULT"):
        with open(os.environ["RESULT"], "w") as f:
            json.dump(result, f, indent=1)

    # 1. the limit, by what arrived at the server; new connections count
    assert result["most requests in any second"] <= RATE
    assert open_at_once <= CONNECTIONS
    # 2. the rows
    collectors = rig.collectors_own_rows(image, key, server, jobs[::4] + [j for i, j in enumerate(jobs) if j.trouble and i % 4], tmp_path)
    different = {}
    for table in ours:
        for job in collectors[table].keys() & {j.id for j in recorded}:
            theirs = collectors[table][job]
            if table == "job_info":  # the site is of the job's last run, by the element that its trace names
                theirs = rig.but_for_the_site(ours, collectors, job, "Made-Up" if recorded_by == "mlclient" else None)
            if table == "trace" and job in ours[table]:
                theirs = rig.but_for_what_we_read(ours[table][job], theirs)  # two columns differ on purpose
            if ours[table].get(job) != theirs:
                different[table, job] = ours[table].get(job), theirs
    assert not different, f"{len(different)} of the rows compared, such as {next(iter(different.items()))}"
    assert not ours["mon_jdls"].keys() - ours["job_info"].keys() and not ours["trace"].keys() - ours["job_info"].keys()
    # 3. in time
    assert share_of_fresh >= 0.99
    # some 610 of the 6,000 in either way of recording, measured: about 200 for each of the three takeovers
    assert len(late_by_design) < 0.2 * len(recorded) and max(late_by_design, default=0) <= 2 * ALLOWED
    assert metrics['job_details_jobs_waiting{kind="jdl",backlog="false"}'] <= 60  # hopeless ones
    # 4. nobody is asked about for ever: test_rows.py waits until they are given up
    most = result["most questions about one job"]
    assert max(most["GetJDL"], most["GetTraceLog"]) <= 10, "five tries, and five more after a restart"
    assert most["GetPS"] <= 20, "asked about with others, at growing intervals"
    # 5. a job that failed, was started again and ended well; those are looked for every ten minutes only
    again = [j.id for j in jobs if j.trouble == "again" and j.second_run[1] + (5 + 10 + 1) * 60 / FASTER < finished]
    assert len(again) >= 2 and all(ours["job_info"][j][2] == "DONE" for j in again)
