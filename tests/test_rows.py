"""The rows are the collector's, whatever a JDL or a trace contains; and no job is asked about for ever."""

from __future__ import annotations

import collections
import os
import re
import shutil
import subprocess
import time

import rig
import world


def test_rows_are_what_the_collector_writes(image, key, server, landing, tmp_path):
    """2,000 ended jobs: once with the fetcher, once with the collector's own loops. Every row is compared, as text."""
    faster = 300  # 5 tries take 85 minutes
    jobs = world.make(2000, time.time() - 3600, 1, (10, 20), again_after=1)
    stub = rig.Stub(image, key, jobs, tmp_path)
    stub.tell("delay 5")
    add = "INSERT INTO job_info (job_id, site, last_update) SELECT unnest(%s), 'Made-Up', now() - interval '20 min'"
    first, later = jobs[:1850], jobs[1850:]
    rig.name_the_made_up_element(landing)
    landing.execute(add, ([j.id for j in first],))
    before = landing.rows("SELECT job_id, last_update FROM job_info")
    guard = tmp_path / "guard.log"
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", 120, 8, faster, ["-Djava.security.manager=Guard", f"-Dguard.log={guard}"])
    fine = [j for j in jobs if j.trouble not in world.HOPELESS]

    for job in later:  # one now and then: tries count only while others get answers
        landing.execute(add, ([job.id],))
        time.sleep(0.4)

    def all_there():
        return landing.rows("SELECT count(*) FROM job_info WHERE jdl_set AND trace_set AND status IS NOT NULL")[0][0] >= len(fine)

    rig.wait_for(all_there, 60)
    hopeless = [sum(j.trouble in t for j in jobs) for t in ({"no jdl", "bad jdl", "hangup"}, {"hangup"})]
    # their status is a final one and their trace says no end: at the fifth try we take it as it is, the collector never
    unended = sorted(j.id for j in jobs if j.trouble == "no end")
    rig.wait_for(lambda: landing.rows("SELECT count(*) FROM trace WHERE job_id = ANY(%s)", (unended,)) == [(len(unended),)], 30)
    rig.wait_for(lambda: [fetcher.metrics()[f'job_details_jobs_given_up{{kind="{k}"}}'] for k in ("jdl", "trace")] == hopeless, 30)
    check_metrics(fetcher.page("metrics"))
    asked_so_far = len(stub.requests())
    time.sleep(3)  # 15 minutes in fast motion
    assert [p.name for p in (fetcher.state / "traces").iterdir()] == ["compact.sh"], "neither files nor empty directories"
    fetcher.kill()
    ours = rig.rows(landing)
    collectors = rig.collectors_own_rows(image, key, server, jobs, tmp_path)

    # Two kinds of trouble were not made for the collector: its client would try a job where the server hangs up six times,
    # and it asks for one status at a time, in a way that has an answer here.
    skip = {j.id for j in jobs if j.trouble in ("hangup", "garbage")}
    made = {j.id: j for j in jobs}
    assert unended and not collectors["trace"].keys() & set(unended) and all(ours["job_info"][i][1] for i in unended), "trace_set"
    told = landing.rows("SELECT job_id FROM trace WHERE savingTimestamp <= 0 OR lastStatusChangeTimestamp < finalTimestamp ORDER BY job_id")
    assert [i for (i,) in told] == unended, "and no other row fits"
    skip_rows = {"job_info": set(unended), "trace": set(unended)}
    for table in ours:
        a = {i: r for i, r in ours[table].items() if i not in skip | skip_rows.get(table, set())}
        b = {i: r for i, r in collectors[table].items() if i not in skip | skip_rows.get(table, set())}
        assert a.keys() == b.keys(), table
        if table == "job_info":  # the site is of the job's last run, by the element that its trace names
            b = {i: rig.but_for_the_site(ours, collectors, i) for i in a}
            assert sum(row[4] == rig.MADE_UP[1] for row in a.values()) > 1900
        if table == "trace":  # two columns differ on purpose: the collector leaves -1 in masterJobID and requestedTTL
            for i in a:
                said = [re.search(pattern, made[i].trace) for pattern in (r"\[Masterjob is (\d+)\]", r"Job asks for a TTL of (\d+) seconds")]
                assert [a[i][6], a[i][9]] == [int(found[1]) if found else -1 for found in said], made[i].trouble
                b[i] = rig.but_for_what_we_read(a[i], b[i])
        different = {i: (a[i], b[i]) for i in a if a[i] != b[i]}
        assert not different, f"{table}: {len(different)} rows, such as {next(iter(different.items()))}"
    assert len(ours["mon_jdls"]) > 1980 and len(ours["trace"]) > 1980
    # these rows of trace were written together with their rows of trace_usage, every one, and are MLClient's all the same
    courses = (
        "SELECT count(*), count(u.job_id), count(*) FILTER (WHERE cardinality(u.rss_mb) = cardinality(u.run_seconds)), "
        "count(*) FILTER (WHERE cardinality(u.run_seconds) > 0) FROM trace t LEFT JOIN trace_usage u USING (job_id)"
    )
    ((traces, written, whole, with_lines),) = landing.rows(courses)
    assert traces == written == whole == len(ours["trace"]) and with_lines > 1800

    # never touched: the ingest goes by it after a failover
    after = dict(landing.rows("SELECT job_id, last_update FROM job_info"))
    assert all(after[job] == t for job, t in before)
    # the library has a way of its own to CERN's web server, LDAP and monitoring
    assert not guard.exists(), guard.read_text()

    # Nobody is asked about for ever.
    asks = collections.Counter((r.kind, job) for r in stub.requests() for job in r.jobs)
    troubles = {j.id: j.trouble for j in jobs}
    for trouble, kind in {"no jdl": "GetJDL", "bad jdl": "GetJDL", "hangup": "GetJDL", "no end": "GetTraceLog", "garbage": "GetPS"}.items():
        times = [asks[kind, i] for i, t in troubles.items() if t == trouble]
        # a status that cannot be read: up to four questions with others, then five alone; and the same once more after the trace
        assert times and all(5 <= n <= (18 if trouble == "garbage" else 5) for n in times), (trouble, times)
    assert not {k: n for k, n in asks.items() if n > 5 and k[0] != "GetPS"}
    # what goes on is the hourly check whether a failed job was started again
    later = stub.requests()[asked_so_far:]
    assert {r.kind for r in later} <= {"GetPS", "connect"}


def check_metrics(text: str) -> None:
    """The format: one block per family, its buckets in order, and what Prometheus's own check finds. That needs promtool,
    which CI installs; elsewhere it may be missing."""
    names = [line.split("{")[0].split(" ")[0].removesuffix("_bucket").removesuffix("_sum").removesuffix("_count") for line in text.splitlines() if not line.startswith("#")]
    blocks = [n for i, n in enumerate(names) if i == 0 or names[i - 1] != n]
    for kind in ("jdl", "trace", "status"):
        limits = [line.split('le="')[1].split('"')[0] for line in text.splitlines() if f'answer_seconds_bucket{{kind="{kind}"' in line]
        assert limits == sorted(limits, key=lambda x: float(x.replace("+Inf", "inf"))) and limits[-1] == "+Inf", limits
    assert len(blocks) == len(set(blocks)), blocks
    promtool = shutil.which("promtool")
    if promtool is None:
        assert os.environ.get("REQUIRE_PROMTOOL") != "1", "promtool not on PATH"
        return
    result = subprocess.run([promtool, "check", "metrics"], input=text, capture_output=True, text=True)
    assert result.returncode == 0 and not result.stderr, result.stderr
