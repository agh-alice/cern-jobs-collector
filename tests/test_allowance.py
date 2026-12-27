"""More than the mean may go out for a while: what is not asked is saved up, and no day gets more than the mean allows.

The allowance itself, with a clock that is handed in: tests/java/Units.java."""

from __future__ import annotations

import math
import random
import time
import urllib.error
from pathlib import Path

import pytest
import rig
import world

# With -Dfetcher.faster=60 the six hours of the allowance are six minutes: 200 in a second and 120 on average make it 28,800
# requests, filled with 100 a second. The tests begin with a file that says far less, so as not to wait for that.
MOST, MEAN, REFILL, FULL, FASTER = 200, 120, 100, 28_800, 60


@pytest.fixture()
def endless(landing):
    """More jobs that lack their JDL, and nothing else, than the tests can ask about."""
    landing.execute(
        "INSERT INTO job_info (job_id, site, trace_set, status, last_update) "
        "SELECT 3500000000 + i, 'Made-Up', true, 'DONE', now() - interval '20 min' FROM generate_series(1, 20000) i"
    )
    return landing


@pytest.fixture()
def stub(image, key, tmp_path):
    """Answers for any job, soon enough that eight connections are never what holds it back."""
    stub = rig.Stub(image, key, world.make(1, time.time() - 3600, 1, (10, 20), troubles={}), tmp_path)
    stub.tell("everybody yes")
    stub.tell("delay 5")
    yield stub
    stub.stop()


def since_the_machine_started() -> int:
    """In ms: the clock the file goes by."""
    return int(1000 * float(Path("/proc/uptime").read_text().split()[0]))


def left_by_the_one_before(tmp_path, says: bytes):
    (tmp_path / "fetcher-state").mkdir()
    (tmp_path / "fetcher-state/allowance").write_bytes(says)


def rate(stub, seconds: float) -> float:
    begin = time.time()
    time.sleep(seconds + 0.2)
    return sum(begin <= r.at < begin + seconds for r in stub.requests()) / seconds


def test_a_peak_goes_at_the_most_until_the_allowance_is_spent_and_a_pause_fills_it_again(image, key, endless, stub, tmp_path):
    left_by_the_one_before(tmp_path, f"900 {since_the_machine_started()}".encode())
    fetcher = rig.Fetcher(image, key, stub.port, endless, tmp_path, "fetcher", MOST, 8, FASTER, mean=MEAN)
    rig.wait_for(lambda: "at full speed" in fetcher.log.read_text(), 30)
    peak, metrics = rate(stub, 3), fetcher.metrics()
    assert 150 < peak <= MOST
    assert metrics["job_details_limit_requests_per_second"] == MOST and metrics["job_details_mean_limit_requests_per_second"] == MEAN
    assert metrics["job_details_allowed_requests_per_second"] == metrics["job_details_ceiling_requests_per_second"] == MOST
    assert 0 < metrics["job_details_allowance_requests"] < 2500

    rig.wait_for(lambda: "saved up is used" in fetcher.log.read_text(), 40)
    time.sleep(1)
    after, metrics = rate(stub, 5), fetcher.metrics()
    print(f"{peak:.0f} requests a second at the peak, {after:.0f} with the allowance used up")
    assert 0.85 * REFILL <= after <= 1.05 * REFILL
    assert metrics["job_details_allowed_requests_per_second"] == metrics["job_details_ceiling_requests_per_second"] == REFILL
    assert metrics["job_details_allowance_requests"] < REFILL

    (fetcher.state / "stop").touch()  # eight minutes of the fast clock with nothing to ask
    time.sleep(8)
    assert 700 < fetcher.metrics()["job_details_allowance_requests"] < 1000
    (fetcher.state / "stop").unlink()
    assert rate(stub, 3) > 150, "the most again, on connections that are opened anew"
    fetcher.kill()


def test_ten_crashes_in_the_same_pod_give_nothing_back(image, key, endless, stub, tmp_path):
    seeded, held = time.time(), 600
    left_by_the_one_before(tmp_path, f"{held} {since_the_machine_started()}".encode())
    chance = random.Random(1)
    for crash in range(11):
        fetcher = rig.Fetcher(image, key, stub.port, endless, tmp_path, "fetcher", MOST, 8, FASTER, mean=MEAN)
        before = len(stub.requests())
        rig.wait_for(lambda: len(stub.requests()) > before + 150, 30)
        if crash == 10:  # the last one uses up what there is, or what was not used would hide what a crash has given back
            spent(fetcher)
        time.sleep(1 + chance.random())
        fetcher.kill()
    sent = [r.at for r in stub.requests()]
    most = held + REFILL * (max(sent) - seeded)
    print(f"{len(sent)} requests over ten crashes, of at most {most:.0f} that the allowance held and that have filled it since")
    assert len(sent) <= most + 8  # one on the way for each connection
    assert len(sent) > 0.3 * most, "and it did ask"
    assert rig.busiest(sent) <= MOST


def spent(fetcher):
    return rig.wait_for(lambda: fetcher.metrics()["job_details_allowance_requests"] < 1, 40, 0.05)


def test_slowing_down_still_wins_when_the_allowance_is_spent(image, key, endless, stub, tmp_path):
    left_by_the_one_before(tmp_path, f"0 {since_the_machine_started()}".encode())
    fetcher = rig.Fetcher(image, key, stub.port, endless, tmp_path, "fetcher", MOST, 8, FASTER, mean=MEAN)
    rig.wait_for(lambda: "at full speed" in fetcher.log.read_text(), 30)
    spent(fetcher)  # what has come in while it started
    assert fetcher.metrics()["job_details_allowed_requests_per_second"] == REFILL
    stub.tell("errors 0.5")
    rig.wait_for(lambda: "slowing down" in fetcher.log.read_text(), 30)
    time.sleep(1.5)
    assert rate(stub, 3) <= 0.55 * REFILL
    assert fetcher.metrics()["job_details_allowed_requests_per_second"] <= REFILL / 2
    fetcher.kill()


@pytest.mark.parametrize("says", [b"", b"nonsense", b"\xff\xfe\x00", b"28800 99999999999999"], ids=["empty", "text", "bytes", "from-later"])
def test_a_state_file_that_cannot_be_trusted_means_nothing_saved_up(image, key, endless, stub, tmp_path, says):
    left_by_the_one_before(tmp_path, says)
    fetcher = rig.Fetcher(image, key, stub.port, endless, tmp_path, "fetcher", MOST, 8, FASTER, mean=MEAN)
    rig.wait_for(lambda: len(stub.requests()) > 100, 30)
    assert fetcher.metrics()["job_details_allowance_requests"] < FULL / 10
    assert "cannot go by" in fetcher.log.read_text()
    fetcher.kill()


def healthy(fetcher) -> bool:
    try:
        return fetcher.page("healthz") == "true"
    except urllib.error.HTTPError as e:
        assert e.code == 503, e
        return False


def test_while_it_cannot_write_what_is_left_it_asks_nothing_and_does_not_look_well(image, key, endless, stub, tmp_path):
    fetcher = rig.Fetcher(image, key, stub.port, endless, tmp_path, "fetcher", MOST, 8, FASTER, mean=MEAN)
    rig.wait_for(lambda: len(stub.requests()) > 100, 30)
    assert healthy(fetcher) and fetcher.metrics()["job_details_allowance_unwritable"] == 0
    (fetcher.state / "allowance.new").mkdir()  # as with a full directory, the next write fails
    rig.wait_for(lambda: fetcher.metrics()["job_details_allowance_unwritable"] == 1, 10)
    time.sleep(1)
    asked = len(stub.requests())
    rig.wait_for(lambda: not healthy(fetcher), 30)  # ten minutes of the fast clock: then the kubelet starts it anew
    assert len(stub.requests()) == asked
    assert fetcher.metrics()["job_details_allowed_requests_per_second"] == 0
    (fetcher.state / "allowance.new").rmdir()
    rig.wait_for(lambda: len(stub.requests()) > asked + 100 and healthy(fetcher), 30)
    fetcher.kill()


def test_with_a_mean_of_0_it_only_looks_and_takes_no_job(image, key, landing, stub, tmp_path):
    jobs = world.make(60, time.time() - 3600, 1, (10, 20), troubles={})
    landing.execute("INSERT INTO job_info (job_id, site, last_update) SELECT unnest(%s), 'Made-Up', now() - interval '20 min'", ([j.id for j in jobs],))
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", MOST, 4, FASTER, mean=0)
    rig.wait_for(lambda: fetcher.metrics().get('job_details_jobs_waiting{kind="jdl",backlog="true"}'), 20)
    time.sleep(2)
    metrics = fetcher.metrics()
    fetcher.kill()
    # what a thread has taken is no longer unasked, and one question about the status takes all 60: JobDetailsLate would not see them
    assert metrics['job_details_jobs_waiting{kind="status",backlog="true"}'] == 60
    assert metrics['job_details_oldest_unasked_seconds{kind="status",backlog="true"}'] > 1000
    assert not stub.requests()


@pytest.mark.parametrize("most, mean, is_", [(200, None, 120), (121, None, 120), (50, None, 50), (200, 60, 60), (100, 120, 120), (0.5, None, 0.5), (200, 1, 1)])
def test_the_mean_and_what_it_is_when_it_is_not_set(image, key, landing, stub, tmp_path, most, mean, is_):
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", most, 0, FASTER, mean=mean)
    metrics = rig.wait_for(lambda: (m := fetcher.metrics()).get("job_details_limit_requests_per_second") and m, 20)
    fetcher.kill()
    assert metrics["job_details_limit_requests_per_second"] == most
    assert metrics["job_details_mean_limit_requests_per_second"] == is_
    assert math.isnan(metrics["job_details_allowance_requests"]) == (most <= is_), "an allowance, only where the most is above the mean"


@pytest.mark.parametrize("most, mean", [(200, "121"), (200, "1e2"), (200, "-1"), (200, "100 "), ("120", "500"), (200, "0.5")])
def test_a_mean_above_what_cern_was_told_or_not_a_plain_number_stops_it(image, key, landing, stub, tmp_path, most, mean):
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", most, 4, 30, mean=mean)
    assert fetcher.process.wait(20) != 0
    assert not stub.requests()


def test_three_days_with_crashes_get_no_more_than_the_mean(image, tmp_path):
    assert image.java("Days", tmp_path, options=["-Dfetcher.faster=8640"]).wait(90) == 0
