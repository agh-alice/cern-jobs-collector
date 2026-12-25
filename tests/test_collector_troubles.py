"""Whatever the database does meanwhile, the table ends up as if nothing had happened."""

from __future__ import annotations

import contextlib
import re
import threading
import time

import collector_rig
import rig

COLLECTOR = "application_name = 'jobs-collector'"


def test_collector_gives_the_same_table_whatever_the_database_does(image, server, empty, tmp_path):
    # five times faster: waits of 0.2 to 2 s between tries, and what was committed in the last 12 s is kept
    collector = collector_rig.Collector(image, empty, tmp_path, faster=5, env={"SILENCE_SECONDS": "3600"})
    collector.wait_up(empty)
    changes = collector_rig.lives(4000)
    batches = [[c.line() for c in changes[at : at + 50]] for at in range(0, len(changes), 50)]
    # and once, in the middle, the past again in halves, as after a new proxy
    batches.insert(len(batches) // 2, [half for c in changes[:500] for half in c.halves()])
    stop = threading.Event()

    def feed():
        for batch in batches:
            collector.send(batch)
            if not stop.is_set():
                time.sleep(0.07)

    feeder = threading.Thread(target=feed)
    feeder.start()

    def admin(*statements: str):
        with contextlib.closing(server.connect("postgres", "postgres")) as db:
            for statement in statements:
                db.cursor().execute(statement)

    def end_sessions():
        admin(f"SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE {COLLECTOR}")

    def reconnect():
        empty.close()

    def failed() -> float:
        return collector.metrics()["writes_failed_total"]

    @contextlib.contextmanager
    def trouble():
        """Something is wrong for as long as this lasts, and the collector must have noticed."""
        before = failed()
        yield
        rig.wait_for(lambda: failed() > before, 15)
        assert collector.process.poll() is None

    time.sleep(1)
    with trouble():  # the database is away
        server.stop()
        time.sleep(2)
        server._serve()
        reconnect()
    time.sleep(1)
    with trouble():  # our sessions are ended
        for _ in range(3):
            end_sessions()
            time.sleep(0.3)
    time.sleep(1)
    with trouble():  # the login is refused
        admin("ALTER ROLE mon_user NOLOGIN")
        end_sessions()
        time.sleep(2)
        admin("ALTER ROLE mon_user LOGIN")
    time.sleep(1)
    with trouble():  # read only
        admin(f"ALTER DATABASE {empty.name} SET default_transaction_read_only = on")
        end_sessions()
        time.sleep(2)
        admin(f"ALTER DATABASE {empty.name} RESET default_transaction_read_only")
    time.sleep(1)
    with trouble():  # somebody holds a lock on the table
        other = empty.connect()
        other.autocommit = False
        other.cursor().execute("LOCK TABLE job_status_changes IN EXCLUSIVE MODE")
        time.sleep(10)
        other.rollback()
        other.close()
    time.sleep(1)
    with trouble():  # an asynchronous replica takes over, without what was committed last
        server.copy_to_replica()
        copied = empty.rows("SELECT count(*) FROM job_status_changes")[0][0]
        rig.wait_for(lambda: empty.rows("SELECT count(*) FROM job_status_changes")[0][0] > copied, 10)
        reconnect()
        server.fail_over()
    stop.set()
    feeder.join()
    collector_rig.wait_rows(empty, changes, 40)
    # after the replica took over, what had been committed on the old one only was written again
    assert max(int(n) for n in re.findall(r"(\d+) of their rows had been missing", collector.log.read_text())) > 0
    metrics = collector.metrics()
    assert metrics["changes_dropped_total"] == 0
    assert collector.total("changes_refused_total") == metrics['changes_refused_total{reason="ambiguous"}'] == 1  # the oldest of that past
    assert collector.process.poll() is None
    collector.kill()
