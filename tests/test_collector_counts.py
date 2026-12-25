"""From MonALISA's summaries to rows of job_counts: what is whole is written once, the rest is left out and counted."""

from __future__ import annotations

import random
import time

import collector_rig
import pytest
import rig
from counts_rig import (
    ALL,
    COLUMNS,
    COVER,
    OF_A_SITE,
    OTHER,
    PREDICATES,
    SITES,
    TOTALS,
    USERS,
    Count,
    all_jobs,
    change_within,
    counts,
    cover,
    has_counts,
    heard,
    jobs,
    only,
    refused,
    run,
    start,
    then,
    wait_counts,
    without,
)
from test_collector_pages import check_metrics


def test_collector_counts_one_result_one_for_each_predicate_or_one_for_each_value_give_the_same_row(image, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    one = [Count(then()), all_jobs(then())]
    few = [Count(then(1)), all_jobs(then(1))]
    each = [Count(then(2)), all_jobs(then(2))]
    of_the_sites = Count(then(), TOTALS, OTHER)  # the sum of the sites, which cannot be taken for one
    collector.send([s.line() for s in one] + [s.of_predicate(i) for s in few for i in range(len(PREDICATES))] + [r for s in each for r in s.lines()] + [of_the_sites.line()])
    wait_counts(empty, one + few + each)
    assert empty.rows("SELECT DISTINCT site FROM job_counts ORDER BY site") == [("(all jobs)",), ("Made_Up",)]
    metrics = collector.metrics()
    assert metrics["counts_rows_written_total"] == 6
    assert metrics['changes_refused_total{reason="other_cluster"}'] == 0 == metrics['changes_refused_total{reason="malformed"}']
    rig.wait_for(lambda: refused(collector, "incomplete") == COVER, 10)
    assert collector.total("counts_refused_total") == COVER
    collector.kill()


def test_collector_counts_table_and_views_are_documented(image, empty, tmp_path):
    collector = start(image, empty, tmp_path, covered=False)
    for relation in ("job_counts", "job_counts_hourly", "job_counts_daily", "job_counts_by_set"):
        assert empty.rows("SELECT obj_description(%s::regclass) IS NOT NULL", (relation,)) == [(True,)], relation
        undocumented = empty.rows("SELECT attname FROM pg_attribute WHERE attrelid = %s::regclass AND attnum > 0 AND col_description(attrelid, attnum) IS NULL", (relation,))
        assert not undocumented, (relation, undocumented)
    columns = empty.rows("SELECT attname::text, atttypid::regtype::text FROM pg_attribute WHERE attrelid = 'job_counts'::regclass AND attnum > 0 ORDER BY attnum")
    assert columns == [("at", "timestamp with time zone"), ("site", "text"), *((c, "integer") for c in COLUMNS), ("written_at", "timestamp with time zone")]
    said = empty.rows("SELECT obj_description('job_counts'::regclass)")[0][0]
    for not_kept in ("ASSIGNED_jobs_R", "SAVED", "SPLIT", "INSERTING", "MERGING"):
        assert not_kept in said
    collector.kill()


def test_collector_counts_what_did_not_come_is_null_and_a_value_that_is_lost_costs_one_set(image, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    less = without(OF_A_SITE, "entered_zombie")
    sets = [
        Count(then(0)),  # CERN does not send three states for sites: NULL
        Count(then(1), jobs=less),  # the one before had one more: part of a set
        Count(then(2), jobs=less),  # as the one before: what CERN sends now
        Count(then(3)),
        Count(then(0), "Other-One"),
        Count(then(1), "Other-One", without(OF_A_SITE, "entered_lost")),  # CERN sends this one only while jobs are lost
    ]
    collector.send(s.line() for s in sets)
    wait_counts(empty, [s for i, s in enumerate(sets) if i != 1])
    rig.wait_for(lambda: refused(collector, "incomplete") == COVER + 1, 15)
    assert "only a part" in collector.log.read_text()
    collector.kill()


def test_collector_counts_the_old_end_of_a_past_that_is_cut_is_left_out(image, empty, tmp_path):
    # CERN cuts each predicate's past at 10,000 values: one reaches further back than the other, and the cut is inside a set
    collector = start(image, empty, tmp_path, covered=False)
    first = only(OF_A_SITE, *PREDICATES[0])
    sets = [Count(then(0), jobs=first), Count(then(1), jobs=first), Count(then(2)), Count(then(3)), Count(then(4))]
    totals = [all_jobs(then(0), first), all_jobs(then(1))]
    collector.send(line for s in sets + totals for line in s.lines())
    wait_counts(empty, sets[3:] + totals[1:])  # the oldest whole one may be the one that is cut
    rig.wait_for(lambda: refused(collector, "incomplete") == 4, 15)
    collector.kill()


def test_collector_counts_the_pasts_of_the_predicates_may_come_one_after_the_other(image, empty, tmp_path):
    collector = start(image, empty, tmp_path, faster=10)  # quiet after 1 s, given up after 12
    sets = [Count(then(i), place) for i in range(3) for place in ("Made_Up", "Other-One")]
    for which in range(len(PREDICATES)):
        collector.send(s.of_predicate(which) for s in sets)
        time.sleep(1.5)  # longer than the quiet that ends a set
    wait_counts(empty, sets, 30)
    collector.kill()


def test_collector_counts_a_set_that_waits_is_no_measure_for_the_next(image, empty, tmp_path):
    collector = start(image, empty, tmp_path, faster=10)  # quiet after 1 s, given up after 12
    first = Count(then(0))
    collector.send([first.line()])
    wait_counts(empty, [first], 30)
    two = [Count(then(1)), Count(then(2))]
    collector.send(s._replace(jobs=without(s.jobs, "entered_zombie")).line() for s in two)  # both half there
    time.sleep(3)  # longer than the quiet that ends a set
    collector.send(s._replace(jobs=only(s.jobs, "entered_zombie")).line() for s in two)
    wait_counts(empty, [first, *two], 30)
    collector.kill()


def test_collector_counts_the_first_set_of_a_place_is_waited_for_longer(image, empty, tmp_path):
    # there is nothing to compare it with: all that shows that it is but a part is that more of it may still come
    collector = start(image, empty, tmp_path, faster=10)  # quiet after 1 s, given up after 12
    one = all_jobs(then())
    lines = one.lines()
    collector.send(lines[:10])
    time.sleep(3)  # longer than the quiet that ends a set
    assert counts(empty) == set()
    collector.send(lines[10:])
    wait_counts(empty, [one], 30)
    collector.kill()


def test_collector_counts_past_again_changes_nothing(image, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    past = [s for i in range(5) for s in (Count(then(i)), Count(then(i), "Other-One"), all_jobs(then(i)))]
    collector.send(line for s in past for line in s.lines())
    wait_counts(empty, past)
    written = empty.rows("SELECT ctid, xmin, * FROM job_counts ORDER BY at, site")
    # once more, in another order, and with other numbers: a row is never changed
    again = [line for s in past for line in s._replace(jobs=jobs(500)).lines()]
    random.Random(1).shuffle(again)
    collector.send(again)
    rig.wait_for(lambda: collector.metrics()["counts_rows_repeated_total"] == len(past), 15)
    assert empty.rows("SELECT ctid, xmin, * FROM job_counts ORDER BY at, site") == written
    time.sleep(2)  # the server's statistics are a moment behind
    assert empty.rows("SELECT coalesce(sum(n_tup_upd + n_tup_del), 0) FROM pg_stat_user_tables WHERE relname = 'job_counts'")[0][0] == 0
    assert collector.metrics()["counts_rows_written_total"] == len(past)
    collector.kill()


def test_collector_counts_of_two_programs_are_those_of_one(image, server, empty, tmp_path):
    both = [run(image, empty, tmp_path, name) for name in ("one", "other")]  # they make the table at once
    for collector in both:
        heard(collector, empty)
        rig.wait_for(lambda: has_counts(empty), 10)
    older = cover()
    sets = [s for i in range(10) for s in (*(Count(then(i), f"Made_Up_{n}") for n in range(20)), all_jobs(then(i)))]
    both[0].send(s.line() for s in older + sets)
    both[1].send([s.line() for s in older] + [line for s in reversed(sets) for line in s.lines()])
    wait_counts(empty, sets, 30)
    for collector in both:
        rig.wait_for(lambda: collector.metrics()["counts_rows_written_total"] + collector.metrics()["counts_rows_repeated_total"] == len(sets), 20)
    assert sum(c.metrics()["counts_rows_written_total"] for c in both) == len(sets)
    assert not [line for line in (server.root / "log").read_text().splitlines() if "ERROR:" in line or "deadlock" in line]
    for collector in both:
        collector.kill()


def test_collector_counts_leaves_out_what_cannot_be_a_number_of_jobs(image, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    at = then()

    def one(node: str, value: str, ms: int = at) -> str:
        return f"{ms}\t{node}\tcluster={SITES}\t{value}"

    malformed = [one("Bad_1", "RUNNING_jobs=-1"), one("Bad_2", "RUNNING_jobs=NaN"), one("Bad_3", "KILLED_jobs_R=Infinity"), one("Bad_4", "WAITING_jobs=1e12")]
    malformed += [one("Bad_5", "RUNNING_jobs=1", 0), one("Bad_6", "RUNNING_jobs=1", collector_rig.now_ms() + 7_200_000)]
    malformed += [one("Bad_7", "RUNNING_jobs=1", collector_rig.now_ms() - 3 * 86_400_000), one("", "RUNNING_jobs=1"), one("Bad\x01", "RUNNING_jobs=1")]
    not_whole = [one("Bad_8", "DONE_jobs_R=0.01234"), one("Bad_9", "RUNNING_jobs=1.5")]
    # as CERN's divisions come out: 511 / 120 and 8 / 120
    near = Count(at, "Near", jobs(0, without=("entered_done", "entered_done_warn"))).line()
    near += "\tDONE_jobs_R=4.258333333333323\tDONE_WARNING_jobs_R=0.06666666666666667"
    expected = tuple({"entered_done": 511, "entered_done_warn": 8}.get(c, i) for i, c in enumerate(COLUMNS))
    # a set with a value that is refused lacks it, and so is but a part of what the set before had
    whole = Count(at, "One_Wrong")
    wrong = Count(then(1), "One_Wrong").line().replace(f"DONE_jobs_R={OF_A_SITE[COLUMNS.index('entered_done')] / 120}", "DONE_jobs_R=0.2512")
    assert "0.2512" in wrong
    collector.send([*malformed, *not_whole, near, whole.line(), wrong])
    wait_counts(empty, [Count(at, "Near", expected), whole])
    rig.wait_for(lambda: refused(collector, "incomplete") == COVER + 1, 15)
    assert refused(collector, "malformed") == len(malformed) and refused(collector, "not_whole") == len(not_whole) + 1
    assert collector.metrics()['changes_refused_total{reason="malformed"}'] == 0
    assert collector.process.poll() is None
    collector.kill()


def test_collector_counts_names_a_value_without_a_column_once(image, empty, tmp_path):
    collector = start(image, empty, tmp_path)
    more = "\tSAVED_jobs=1\tASSIGNED_jobs_R=0.5\tA_NEW_STATE_jobs=2\tDONE_jobs=3\tbad name\x01=1"
    total = [all_jobs(then(i)) for i in range(3)]
    collector.send(s.line() + more for s in total)
    wait_counts(empty, total)
    later = all_jobs(then(3))  # once: then() reads the clock, and the next call can be a millisecond later
    collector.send([later.line() + more])
    wait_counts(empty, total + [later])
    log = collector.log.read_text()
    for name in ("SAVED_jobs", "ASSIGNED_jobs_R", "A_NEW_STATE_jobs", "DONE_jobs"):
        assert log.count(f" {name}") == 1, name
    assert "\x01" not in log
    collector.kill()


def test_collector_counts_refuses_a_users_node_and_never_names_it(image, empty, tmp_path):
    # it is never asked for (test_collector_subscription.py); if one comes all the same, it is left out unread
    collector = start(image, empty, tmp_path)
    at = then()
    users = [Count(at, "somebody-made-up", ALL, USERS).line(), *Count(at, "nobody_at_all", ALL, USERS).results(6)]
    wrong = f"{at}\tsomebody-made-up\tcluster={USERS}\tRUNNING_jobs=NaN\ta_state_of_somebody=1"
    collector.send([*users, wrong, Count(at).line()])
    wait_counts(empty, [Count(at)])
    rig.wait_for(lambda: refused(collector, "user") == len(users) + 1, 10)
    said = collector.log.read_text() + collector.page("metrics")
    assert "somebody" not in said and "nobody_at_all" not in said
    assert "alice_jobs_running" not in collector.metrics()
    collector.kill()


def test_collector_counts_metrics_and_the_gauges_of_all_jobs(image, empty, tmp_path):
    collector = start(image, empty, tmp_path, covered=False)
    before = collector.metrics()
    of_sites, of_all = 'counts_last_timestamp_seconds{of="sites"}', 'counts_last_timestamp_seconds{of="all_jobs"}'
    assert before[of_sites] == 0 == before[of_all] and "alice_jobs_running" not in before and "alice_jobs_waiting" not in before
    at = collector_rig.now_ms() - 600_000 + 4000  # in four seconds ten minutes old
    sets = [all_jobs(at - 240_000), all_jobs(at), all_jobs(at - 120_000, OTHER), Count(at, jobs=OTHER)]
    collector.send(s.line() for s in sets)  # an older one after the newest, as a past may come again
    rig.wait_for(lambda: collector.metrics().get("alice_jobs_running") == ALL[0], 3, 0.05)  # of all jobs, not of a site
    assert collector.metrics()["alice_jobs_waiting"] == ALL[1]
    check_metrics(collector.page("metrics"))
    wait_counts(empty, sets[1:3])
    rig.wait_for(lambda: collector.metrics()[of_all] == at / 1000, 10)
    assert collector.metrics()[of_sites] == 0, "the one of the sites is at the old end of their past: it is not in the table"
    rig.wait_for(lambda: "alice_jobs_running" not in collector.metrics(), 10)
    assert "alice_jobs_waiting" not in collector.metrics()
    collector.kill()


def test_collector_counts_switched_off_has_no_table_and_no_metrics(image, empty, tmp_path):
    collector = start(image, empty, tmp_path, COUNTS="off")
    collector.send([Count(then()).line(), all_jobs(then()).line()])
    time.sleep(4)  # two rounds, if there were any
    change_within(collector, empty, 7_000_000, 5)
    assert not has_counts(empty)
    metrics = collector.metrics()
    assert not [name for name in metrics if name.startswith(("counts_", "alice_jobs"))]
    assert metrics['changes_refused_total{reason="other_cluster"}'] == 2, "what is not asked for"
    collector.kill()


@pytest.mark.parametrize("name, value", [("COUNTS", "yes"), ("COUNTS", ""), ("COUNTS_HISTORY_SECONDS", "-1"), ("COUNTS_HISTORY_SECONDS", "an hour")])
def test_collector_counts_a_wrong_setting_ends_the_program_saying_which(image, empty, tmp_path, name, value):
    collector = run(image, empty, tmp_path, **{name: value})
    assert collector.process.wait(30) != 0
    assert f"{name} is " in collector.log.read_text()


def test_collector_counts_keeps_only_so_many_and_drops_the_newest(image, server, empty, tmp_path):
    collector = start(image, empty, tmp_path, options=("-Dcollector.mostCounts=5",))
    rig.wait_for(lambda: refused(collector, "incomplete") == COVER, 15)  # gone, and the room is free again
    server.stop()
    sets = [Count(then(i)) for i in range(8)]
    collector.send(s.line() for s in sets)
    rig.wait_for(lambda: refused(collector, "full") == 3, 10)
    server._serve()
    empty.close()
    wait_counts(empty, sets[:5])
    collector.send([sets[7].line()])  # there is room again
    wait_counts(empty, sets[:5] + [sets[7]])
    collector.kill()


def test_collector_counts_a_past_as_cern_gives_it_is_written_while_the_changes_go_on(image, empty, tmp_path):
    collector = start(image, empty, tmp_path, faster=10)  # quiet after 1 s, written every 6 s
    places = [f"Made_Up-Site_{n}" for n in range(67)]
    # 30 sets, one every 2 minutes, each value in a result of its own: 53,000 results, about the most CERN gives
    past = [
        s
        for i in range(30)
        for s in (*(Count(then(i), p, jobs(1000 + i, without=("entered_error_i", "entered_error_m", "entered_error_w"))) for p in places), all_jobs(then(i), jobs(70_000 + i)))
    ]
    began = time.monotonic()
    collector.send(line for s in past for line in s.lines())
    sent = time.monotonic() - began
    change_within(collector, empty, 7_000_000, 5)
    rig.wait_for(lambda: empty.rows("SELECT count(*) FROM job_counts")[0][0] == len(past), 60, 0.2)
    took = time.monotonic() - began
    wait_counts(empty, past, 5)
    metrics = collector.metrics()
    assert metrics["writes_failed_total"] == 0 == metrics["counts_writes_failed_total"] and collector.total("counts_refused_total") <= COVER
    empty.execute("VACUUM job_counts")
    table, indexes = empty.rows("SELECT pg_table_size('job_counts'), pg_indexes_size('job_counts')")[0]
    print(f"\n{len(past)} rows: sent in {sent:.1f} s, all written after {took:.1f} s; {table / len(past):.0f} bytes a row in the table and {indexes / len(past):.0f} in its index")
    collector.kill()
