"""What the tests of CERN's counts share: summaries as MonALISA's results would bring them, as lines for the collector, and
what job_counts should then hold. All sites, users and numbers here are made up."""

from __future__ import annotations

import time
from typing import NamedTuple

import collector_rig
import rig
from collector_rig import Change

SITES, USERS, TOTALS = "ALICE_Sites_Jobs_Summary", "ALICE_Users_Jobs_Summary", "_TOTALS_"
STATES = ("RUNNING", "WAITING", "ASSIGNED", "STARTED", "SAVING")
ENTERED = (
    "STARTED", "DONE", "DONE_WARNING", "ERROR_A", "ERROR_E", "ERROR_EW", "ERROR_I", "ERROR_IB", "ERROR_M", "ERROR_R", "ERROR_RE",
    "ERROR_S", "ERROR_SPLT", "ERROR_SV", "ERROR_V", "ERROR_VN", "ERROR_VT", "ERROR_W", "EXPIRED", "FAILED", "KILLED", "ZOMBIE", "LOST", "ERR",
)  # fmt: skip
SHORT = {"DONE_WARNING": "done_warn", "ERR": "any_error"}
# column of job_counts: CERN's name of it. One that ends in _R comes as the number of jobs divided by 120
NAMES = {f"{s.lower()}_jobs": f"{s}_jobs" for s in STATES} | {f"entered_{SHORT.get(s, s.lower())}": f"{s}_jobs_R" for s in ENTERED}
COLUMNS = tuple(NAMES)
ROWS = f"SELECT (extract(epoch FROM at) * 1000)::bigint, site, {', '.join(COLUMNS)} FROM job_counts"
# the columns of each predicate of the sites; test_collector_subscription.py finds the same in the library's settings
PREDICATES = (
    ("running_jobs", "waiting_jobs", "assigned_jobs", "started_jobs", "saving_jobs", "entered_started"),
    ("entered_done", "entered_done_warn", "entered_killed", "entered_failed", "entered_error_a", "entered_error_i"),
    ("entered_expired", "entered_zombie", "entered_any_error", "entered_error_v", "entered_error_m", "entered_error_w"),
    ("entered_error_e", "entered_error_ib", "entered_error_vn", "entered_error_vt", "entered_error_ew", "entered_error_splt"),
    ("entered_error_r", "entered_error_re", "entered_error_s", "entered_error_sv", "entered_lost"),
)
# the sites of the cover sets, which are older than every past here reaches whole: never written
COVER = 2


def jobs(first: int = 100, without=()) -> tuple:
    """A number for every column, each another; None for those that are not said."""
    return tuple(None if column in without else first + i for i, column in enumerate(COLUMNS))


ALL = jobs()
OTHER = jobs(1000)
NOT_OF_SITES = ("entered_error_i", "entered_error_m", "entered_error_w")  # CERN does not send them for sites
OF_A_SITE = jobs(without=NOT_OF_SITES)


def without(numbers: tuple, *columns: str) -> tuple:
    return tuple(None if column in columns else n for column, n in zip(COLUMNS, numbers))


def only(numbers: tuple, *columns: str) -> tuple:
    return tuple(n if column in columns else None for column, n in zip(COLUMNS, numbers))


class Count(NamedTuple):
    """What the summaries say about one place at one time."""

    ms: int
    node: str = "Made_Up"
    jobs: tuple = OF_A_SITE
    cluster: str = SITES

    def values(self) -> list[str]:
        return [f"{NAMES[c]}={n / 120 if NAMES[c].endswith('_R') else n!r}" for c, n in zip(COLUMNS, self.jobs) if n is not None]

    def results(self, most: int) -> list[str]:
        """In results of so many values at most."""
        values = self.values()
        return ["\t".join([str(self.ms), self.node, f"cluster={self.cluster}", *values[i : i + most]]) for i in range(0, len(values), most)]

    def line(self) -> str:
        """All in one result, as a live one may have them."""
        return self.results(len(COLUMNS))[0]

    def of_predicate(self, which: int) -> str:
        """The result that one of the predicates of the sites would bring."""
        return self._replace(jobs=only(self.jobs, *PREDICATES[which])).line()

    def lines(self) -> list[str]:
        """Each value in a result of its own, as a past has them."""
        return self.results(1)

    def row(self) -> tuple:
        return (self.ms, "(all jobs)" if self.cluster == USERS else self.node, *self.jobs)


def all_jobs(ms: int, numbers: tuple = ALL) -> Count:
    return Count(ms, TOTALS, numbers, USERS)


def then(sets_later: float = 0) -> int:
    """The time of a set, about an hour ago."""
    return collector_rig.now_ms() - 3_600_000 + int(120_000 * sets_later)


def cover() -> list[Count]:
    """Every value once, longer ago than all else: a past has sets whole only if it reaches further back than they do."""
    return [Count(then(-2), "Cover", ALL), all_jobs(then(-2))]


def has_counts(db) -> bool:
    return db.rows("SELECT to_regclass('job_counts') IS NOT NULL")[0][0]


def counts(db) -> set[tuple]:
    return set(db.rows(ROWS)) if has_counts(db) else set()


def wait_counts(db, sets, seconds: float = 20) -> None:
    """Until job_counts has exactly these."""
    expected = {s.row() for s in sets}
    until = time.monotonic() + seconds
    while time.monotonic() < until and counts(db) != expected:
        time.sleep(0.1)
    found = counts(db)
    assert found == expected, f"missing: {sorted(expected - found, key=str)[:3]}, not expected: {sorted(found - expected, key=str)[:3]}"


def run(image, db, work, name: str = "collector", faster: float = 30, options=(), **env) -> collector_rig.Collector:
    """A collector in fast motion: at 30, quiet after a third of a second, written every 2, given up after 4."""
    return collector_rig.Collector(image, db, work, name, env={"SILENCE_SECONDS": "86400", **env}, faster=faster, options=options)


def heard(collector, db) -> collector_rig.Collector:
    """Up, and with one change heard: from then on, in fast motion, silence does not end it."""
    collector.wait_up(db)
    collector.tell([Change(6_000_000, 15, collector_rig.now_ms())])
    rig.wait_for(lambda: collector.metrics()["rows_written_total"] + collector.metrics()["rows_repeated_total"] >= 1, 10)
    return collector


def start(image, db, work, *args, covered: bool = True, **how) -> collector_rig.Collector:
    """Up, with its table of counts, and with a past that reaches further back than the sets of a test."""
    collector = heard(run(image, db, work, *args, **how), db)
    if how.get("COUNTS") != "off":
        rig.wait_for(lambda: has_counts(db), 10)
        if covered:
            collector.send(s.line() for s in cover())
    return collector


def refused(collector, reason: str) -> float:
    return collector.metrics()[f'counts_refused_total{{reason="{reason}"}}']


def change_within(collector, db, job: int, seconds: float) -> None:
    change = Change(job, 15, collector_rig.now_ms())
    collector.tell([change])
    rig.wait_for(lambda: change.row() in collector_rig.rows(db), seconds, 0.05)
