"""The one thing of MonalisaSource that can be tried without MonALISA: the subscription in the library's settings."""

from __future__ import annotations

import subprocess

import pytest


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
