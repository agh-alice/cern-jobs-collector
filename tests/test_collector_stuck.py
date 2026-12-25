"""A connection that neither answers nor breaks."""

from __future__ import annotations

import time

import collector_rig
import rig


def test_collector_breaks_off_a_write_into_a_dead_connection_and_tries_again(image, server, empty, tmp_path):
    road = rig.SlowRoad(server, 0.1)
    # ten times faster: a call may take 6 s; the driver itself would wait 30
    collector = collector_rig.Collector(image, empty, tmp_path, env={"POSTGRES_PORT": str(road.port), "SILENCE_SECONDS": "86400"}, faster=10)
    collector.wait_up(empty)
    lock = empty.connect()
    lock.autocommit = False
    lock.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
    changes = collector_rig.lives(1000)[:5000]
    collector.tell(changes)
    rig.wait_for(lambda: empty.rows("SELECT count(*) FROM pg_stat_activity WHERE application_name = 'jobs-collector' AND wait_event_type = 'Lock'")[0][0] == 1, 20, 0.05)
    road.cut = True  # nothing comes through any more, in either direction, and nobody is told
    began = time.monotonic()
    lock.rollback()
    lock.close()
    rig.wait_for(lambda: "breaking the connection off" in collector.log.read_text(), 15, 0.1)
    road.cut = False  # a new connection gets through
    collector_rig.wait_rows(empty, changes, 20)
    assert time.monotonic() - began < 25
    collector.kill()
