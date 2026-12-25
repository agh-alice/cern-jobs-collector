"""More than the mean may go out for a while: what is not asked is saved up, and no day gets more than the mean allows.

The allowance itself, with a clock that is handed in: tests/java/Units.java."""

from __future__ import annotations

import math
import random
import time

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


def left_by_the_one_before(tmp_path, says: bytes):
    (tmp_path / "fetcher-state").mkdir()
    (tmp_path / "fetcher-state/allowance").write_bytes(says)


def rate(stub, seconds: float) -> float:
    begin = time.time()
    time.sleep(seconds + 0.2)
    return sum(begin <= r.at < begin + seconds for r in stub.requests()) / seconds


def test_a_peak_goes_at_the_most_until_the_allowance_is_spent_and_a_pause_fills_it_again(image, key, endless, stub, tmp_path):
    left_by_the_one_before(tmp_path, f"900 {int(1000 * time.time())}".encode())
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
    left_by_the_one_before(tmp_path, f"{held} {int(1000 * seeded)}".encode())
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
    left_by_the_one_before(tmp_path, f"0 {int(1000 * time.time())}".encode())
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


@pytest.mark.parametrize("says", [b"", b"nonsense", b"\xff\xfe\x00", b"0 99999999999999"], ids=["empty", "text", "bytes", "from-the-future"])
def test_a_broken_state_file_means_full(image, key, endless, stub, tmp_path, says):
    left_by_the_one_before(tmp_path, says)
    fetcher = rig.Fetcher(image, key, stub.port, endless, tmp_path, "fetcher", MOST, 8, FASTER, mean=MEAN)
    rig.wait_for(lambda: len(stub.requests()) > 100, 30)
    assert fetcher.metrics()["job_details_allowance_requests"] > FULL - 500
    assert "cannot go by" in fetcher.log.read_text()
    fetcher.kill()


@pytest.mark.parametrize("most, mean, is_", [(200, None, 120), (121, None, 120), (50, None, 50), (200, 60, 60), (100, 120, 120)])
def test_the_mean_and_what_it_is_when_it_is_not_set(image, key, landing, stub, tmp_path, most, mean, is_):
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", most, 0, FASTER, mean=mean)
    metrics = rig.wait_for(lambda: (m := fetcher.metrics()).get("job_details_limit_requests_per_second") and m, 20)
    fetcher.kill()
    assert metrics["job_details_limit_requests_per_second"] == most
    assert metrics["job_details_mean_limit_requests_per_second"] == is_
    assert math.isnan(metrics["job_details_allowance_requests"]) == (most <= is_), "an allowance, only where the most is above the mean"


@pytest.mark.parametrize("most, mean", [(200, "121"), (200, "1e2"), (200, "-1"), (200, "100 "), ("120", "500")])
def test_a_mean_above_what_cern_was_told_or_not_a_plain_number_stops_it(image, key, landing, stub, tmp_path, most, mean):
    fetcher = rig.Fetcher(image, key, stub.port, landing, tmp_path, "fetcher", most, 4, 30, mean=mean)
    assert fetcher.process.wait(20) != 0
    assert not stub.requests()


def test_three_days_with_crashes_get_no_more_than_the_mean(image, tmp_path):
    assert image.java("Days", tmp_path, options=["-Dfetcher.faster=8640"]).wait(90) == 0
