"""The one thing of MonalisaSource that can be tried without MonALISA: the subscription in the library's settings."""

from __future__ import annotations

import subprocess

import pytest
from counts_rig import NAMES, PREDICATES, SITES, TOTALS, USERS


@pytest.mark.parametrize("seconds, begins", [(960, -960_000), (0, -1)])
def test_collector_subscription_is_read_by_the_library_as_meant(image, seconds, begins):
    process = image.java("CollectorSubscription", seconds, stdout=subprocess.PIPE, text=True)
    said, _ = process.communicate(timeout=60)
    assert said.strip().splitlines()[-1] == f"* TaskQueue_Jobs_ALICE * {begins} -1 [jobID, statusID] null"
    assert process.returncode == 0


def test_collector_settings_leave_the_times_alone_and_subscribe_no_filter(image, tmp_path):
    # by default the library puts "now" for a time more than a day old or a minute ahead, and subscribes a filter
    process = image.java("CollectorLibrary", tmp_path, stdout=subprocess.PIPE, text=True)
    said, _ = process.communicate(timeout=60)
    assert [line for line in said.splitlines() if line.startswith(("time kept:", "filters:"))] == ["time kept: true", "time kept: true", "filters: 0 null"], said
    assert process.returncode == 0


def test_collector_settings_limit_what_the_library_keeps_in_memory(image, tmp_path):
    # else it is worked out from the heap, all of which it may fill: 5.5 million values in operation
    process = image.java("CollectorLibrary", tmp_path, stdout=subprocess.PIPE, text=True)
    said, _ = process.communicate(timeout=60)
    assert "values in memory: 65536" in said.splitlines(), said


def subscribed(image, tmp_path, *settings) -> tuple[list[list[str]], list[str]]:
    """The predicates as the library reads them from the settings, and what of the users' cluster would pass them."""
    process = image.java("CollectorLibrary", tmp_path, *settings, stdout=subprocess.PIPE, text=True)
    said, _ = process.communicate(timeout=60)
    assert process.returncode == 0
    predicates = [line.split(" ")[1:] for line in said.splitlines() if line.startswith("predicate:")]
    return predicates, [line.removeprefix("passes: ") for line in said.splitlines() if line.startswith("passes:")]


def test_collector_subscription_asks_for_the_counts_of_the_sites_in_parts_and_of_all_jobs_and_never_of_a_user(image, tmp_path):
    (status, *sites, users), passes = subscribed(image, tmp_path)
    assert status == ["TaskQueue_Jobs_ALICE", "*", "-960000", "-1", "jobID,statusID"]
    # the users' cluster: the one node that is no user, in the predicate itself, with every value it has
    assert users == [USERS, TOTALS, "-3600000", "-1", "*"]
    assert passes == [f"{USERS} {TOTALS}"], "not one other node, whatever the other predicates say"
    # a past is cut at 10,000 values for each predicate: at most six names in each of the sites'
    assert [s[:4] for s in sites] == [[SITES, "*", "-3600000", "-1"]] * len(PREDICATES)
    assert [s[4].split(",") for s in sites] == [[NAMES[c] for c in columns] for columns in PREDICATES]
    assert all(len(columns) <= 6 for columns in PREDICATES) and sorted(c for columns in PREDICATES for c in columns) == sorted(NAMES)
    # at most five names besides these: ERROR_I, M and W, which CERN does not send for sites, and LOST, which it does, so that
    # one predicate has six that come and limits the reach of the sites to some 49 minutes. In each is a state that every
    # site has, so that no site lacks a whole predicate for want of rare errors
    seldom = {"entered_error_i", "entered_error_m", "entered_error_w", "entered_lost"}
    assert all(len(set(columns) - seldom) <= 5 for columns in PREDICATES)
    of_every_site = ("running_jobs", "assigned_jobs", "started_jobs", "saving_jobs", "entered_done")
    assert all(state in columns for state, columns in zip(of_every_site, PREDICATES, strict=True))


def test_collector_subscription_without_counts_asks_for_the_changes_alone(image, tmp_path):
    predicates, passes = subscribed(image, tmp_path, "COUNTS=off")
    assert [p[0] for p in predicates] == ["TaskQueue_Jobs_ALICE"] and passes == []


def test_collector_subscription_takes_the_past_of_the_counts_from_its_setting(image, tmp_path):
    predicates, _ = subscribed(image, tmp_path, "COUNTS_HISTORY_SECONDS=0")
    assert [p[2] for p in predicates] == ["-960000"] + ["-1"] * (len(PREDICATES) + 1)
