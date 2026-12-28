"""The targets for operation, against a stand-in for kubectl: no cluster is asked for anything."""

from __future__ import annotations

import re
import shlex
import subprocess
import time
from pathlib import Path

import pytest
from stand_in import REPO, StandIn, make

HERE = ("NAMESPACE=jobs", "CONTEXT=ours")
# tests/test_questions.py runs `status` against what the fetcher really says
PAGE = """job_details_limit_requests_per_second 120
job_details_allowed_requests_per_second {allowed}
job_details_jobs_waiting{{kind="jdl",backlog="false"}} 3
job_details_jobs_waiting{{kind="jdl",backlog="true"}} 0
job_details_jobs_waiting{{kind="status",backlog="false"}} 40
job_details_jobs_waiting{{kind="status",backlog="true"}} 0
job_details_jobs_waiting{{kind="trace",backlog="false"}} 12
job_details_jobs_waiting{{kind="trace",backlog="true"}} 0
job_details_oldest_unasked_seconds{{kind="jdl",backlog="false"}} 6
job_details_oldest_unasked_seconds{{kind="status",backlog="false"}} 330
job_details_oldest_unasked_seconds{{kind="trace",backlog="false"}} {trace}
"""


COLLECTOR_PAGE = """jobs_collector_last_change_timestamp_seconds {heard}
jobs_collector_start_timestamp_seconds {started}
jobs_collector_changes_waiting {waiting}
jobs_collector_oldest_waiting_seconds {oldest}
jobs_collector_changes_dropped_total 0
jobs_collector_reconnects_total 1
"""


def collector_page(heard=2.0, started=5000.0, waiting=7, oldest=0.4) -> str:
    """`heard` and `started`: so many seconds ago; None is never."""
    now = time.time()
    return COLLECTOR_PAGE.format(heard=0 if heard is None else f"{now - heard:.3f}", started=f"{now - started:.3f}", waiting=waiting, oldest=oldest)


class Cluster:
    """What kubectl answers. `labels`: whether the Deployments were installed with the chart."""

    def __init__(self, tmp_path: Path, labels=True, mlclient="mlclient", collector="", ready="1", newest="1|12345", change="2", complete="1000|100.0|99.9|99.8|20.0|99.7",
                 wrong="0", earlier="900|0.04", usage="950|99.4|1.2", usage_table="t", queue="900|100.0|9.5|7.0|0.0|100.0", queue_columns="t", text="900|99.4|2|1150|1121", text_table="t", without_end="3", unnamed=(), allowed=120.0, trace=300, stopped=False, pods=None, states=None):  # fmt: skip
        self.bin, self.state = tmp_path / "bin", tmp_path / "state"
        self.state.mkdir(exist_ok=True)
        if stopped:
            (self.state / "stop").touch()
        (tmp_path / "page").write_text(PAGE.format(allowed=allowed, trace=trace))
        installed = {"mlclient": mlclient, "collector": collector, "fetcher": "job-details-fetcher"}
        # of the new collector: what collector_page is told for each, now and not when the tests were read; None: does not answer
        pods = {pod: None if page is None else collector_page(**page) for pod, page in (pods or {"one": {}, "two": {}}).items()}
        for pod, page in pods.items():
            if page is not None:
                (tmp_path / f"page-{pod}").write_text(page)
        answers = {"'config current-context'": "echo somebody-elses", "'config view '*": "echo https://cluster.example:6443"}
        for part, name in installed.items():
            answers[f"*'get deployment --output=name '*component={part}*"] = f"echo {'deployment.apps/' + name if labels and name else ''}"
            if name:
                answers[f"*'get deployment {name} --output=name'"] = f"echo deployment.apps/{name}"
                answers[f"*'get deployment {name} '*readyReplicas*"] = f"echo '1|{ready}'"
        answers |= {
            "*'get deployment '*": 'echo "Error from server (NotFound)" >&2; exit 1',
            # name|when it is deleted|why it waits|ready|restarts, of the new collector; `states` for the ones that do not just run
            "*'get pods '*deletionTimestamp*": f"printf '%s\\n' {' '.join(shlex.quote(pod + '|' + (states or {}).get(pod, '||true|0')) for pod in pods)}",
            "*'get pods '*": "echo 'a-pod Running 0,0 2026-12-25T00:00:00Z'",
            "*' psql '*": f'sql=$(cat); case "$sql" in *"TO STDOUT"*) echo "at,site,running_jobs" ;; *jdl_set*) echo "{complete}" ;; *startedtimestamp*) echo {wrong} ;; *"trace_read_at < last_update"*) printf "%s\\n" 101 102 ;; *finaltimestamp*) echo "{earlier}" ;; *"NOT LIKE"*) echo "{without_end}" ;; *site_names*) printf "%s\\n" {" ".join(shlex.quote(line) for line in unnamed)} ;; *pg_attribute*) echo {queue_columns} ;; *resubmissions*) echo "{queue}" ;; *job_status_changes*) echo {change} ;; *to_regclass*trace_text*) echo {text_table} ;; *trace_text*) echo "{text}" ;; *to_regclass*) echo {usage_table} ;; *trace_usage*) echo "{usage}" ;; *) echo "{newest}" ;; esac',
            "*' exec pod/'*/metrics": f'all="$*"; pod=${{all##*exec pod/}}; date "+# now %s"; cat "{tmp_path}/page-${{pod%% *}}"',
            "*' curl '*/metrics": f"cat {tmp_path}/page",
            # the two things done with the texts of the traces, by the fetcher's own program in its pod
            "*'TextTool read '*": "echo 'a made-up text'",
            "*'TextTool dictionary '*": "echo done",
            # what the scripts let a pod do, with the directory of the test as its own
            "*' -- sh -c '*": f'while [ "$1" != -- ]; do shift; done; shift; STATE_DIR={self.state} "$@"',
            "*' rollout '*|*' logs '*": "echo done",
            "*": 'echo "the stand-in does not know: $*" >&2; exit 1',
        }
        self.kubectl = StandIn(self.bin, "kubectl", answers)

    def make(self, *arguments, **environment):
        return make(REPO, self.bin, *arguments, **environment)

    @property
    def changes(self) -> list[str]:
        return [c for c in self.kubectl.calls if " rollout " in c or "touch" in c or "rm -f" in c or " patch " in c or "TextTool dictionary" in c and not c.endswith(" dry")]


READING = [("status",), ("verify",), ("logs", "PART=fetcher"), ("metrics", "PART=fetcher"), ("counts",), ("traces-out-of-date",), ("trace-text", "JOB=1")]
CHANGING = [("fetcher-stop",), ("fetcher-go",), ("fetcher-restart",), ("mlclient-restart",), ("trace-text-dictionary",)]


def ids(arguments):
    return arguments[0]


@pytest.mark.parametrize("target", READING + CHANGING, ids=ids)
def test_each_says_which_cluster_it_talks_to(tmp_path, target):
    result = Cluster(tmp_path).make(*target, *HERE)
    said = result.stdout + result.stderr
    assert "Cluster https://cluster.example:6443, context ours, namespace jobs" in said, said


@pytest.mark.parametrize("target", READING + CHANGING, ids=ids)
def test_each_stops_where_its_deployments_are_not(tmp_path, target):
    """As when KUBECONFIG is that of another project."""
    cluster = Cluster(tmp_path, labels=False)
    result = cluster.make(*target, *HERE, "CONFIRM=yes")
    assert result.returncode == 2 and "Is this the right cluster?" in result.stderr, result.stderr
    assert not [c for c in cluster.kubectl.calls if " exec " in c or " logs " in c] and not cluster.changes


@pytest.mark.parametrize("target", READING + CHANGING, ids=ids)
def test_each_wants_a_namespace(tmp_path, target):
    result = Cluster(tmp_path).make(*target, "CONTEXT=ours")
    assert result.returncode == 2 and "NAMESPACE= is not set" in result.stderr


@pytest.mark.parametrize("target", CHANGING, ids=ids)
def test_what_changes_something_wants_the_cluster_on_the_command_line(tmp_path, target):
    cluster = Cluster(tmp_path)
    result = cluster.make(*target, "NAMESPACE=jobs", "CONFIRM=yes", KUBECONFIG="/somebody/elses", CONTEXT="theirs", CLUSTER_GIVEN="yes")
    assert result.returncode == 2 and "name the cluster on the command line" in result.stderr
    assert cluster.kubectl.calls == []


@pytest.mark.parametrize("given", ["KUBECONFIG=/ours", "CONTEXT=ours"])
@pytest.mark.parametrize("target", CHANGING, ids=ids)
def test_what_changes_something_says_so_and_waits_for_the_word(tmp_path, target, given):
    cluster = Cluster(tmp_path)
    result = cluster.make(*target, "NAMESPACE=jobs", given, CONFIRM="yes")
    assert result.returncode == 2 and "CONFIRM=yes" in result.stderr
    assert "job-details-fetcher" in result.stdout or "mlclient" in result.stdout
    assert cluster.changes == []
    assert cluster.make(*target, "NAMESPACE=jobs", given, "CONFIRM=yes").returncode == 0
    assert cluster.changes


def test_a_kubeconfig_from_the_environment_is_named_when_it_is_only_looked_at(tmp_path):
    result = Cluster(tmp_path).make("status", "NAMESPACE=jobs", KUBECONFIG="/somebody/elses")
    assert "context somebody-elses, namespace jobs (/somebody/elses)" in result.stdout


def test_status_of_a_good_day(tmp_path):
    result = Cluster(tmp_path, collector="jobs-collector").make("status", *HERE)
    assert result.returncode == 0, result.stdout + result.stderr
    for said in (
        "mlclient: 1 of 1 pods ready",
        "newest report 1 s ago; 12345 jobs",
        "newest change 2 s ago",
        "may ask 120.0 times a second of at most 120",
        "trace: 12 wait",
        "All is well.",
    ):
        assert said in result.stdout, said


@pytest.mark.parametrize(
    "trouble, says",
    [
        ({"ready": ""}, "mlclient has 0 of 1 pods ready"),
        ({"newest": "61|0"}, "nobody has written a report into job_info for 61 s"),
        ({"newest": "|0"}, "nobody has written a report into job_info for a long time"),
        ({"collector": "jobs-collector", "change": "300"}, "nobody has written a change into job_status_changes for 300 s"),
        ({"allowed": 30.0}, "less than half its speed"),
        ({"trace": 1300}, "more than 20 minutes for the first question about their trace"),
        ({"stopped": True}, "somebody has stopped the fetcher"),
    ],
    ids=lambda value: next(iter(value)) if isinstance(value, dict) else "",
)
def test_status_fails_when_something_is_not_well(tmp_path, trouble, says):
    result = Cluster(tmp_path, **trouble).make("status", *HERE)
    assert result.returncode == 2 and "NOT WELL" in result.stdout and says in result.stdout, result.stdout + result.stderr


def with_an_allowance(tmp_path, allowed, ceiling, left) -> Cluster:
    """200 in a second and 60 on average: with the allowance used up it asks 50."""
    cluster = Cluster(tmp_path)
    page = PAGE.format(allowed=allowed, trace=300).replace("limit_requests_per_second 120", "limit_requests_per_second 200")
    (tmp_path / "page").write_text(
        f"{page}job_details_mean_limit_requests_per_second 60\njob_details_ceiling_requests_per_second {ceiling}\njob_details_allowance_requests {left}\n"
    )
    return cluster


def test_status_does_not_take_a_spent_allowance_for_a_slow_down(tmp_path):
    result = with_an_allowance(tmp_path, allowed=50, ceiling=50, left=0).make("status", *HERE)
    assert result.returncode == 0, result.stdout + result.stderr
    assert "may ask 50 times a second of at most 200" in result.stdout and "on average over a day at most 60: 0 left" in result.stdout, result.stdout


def test_status_sees_a_slow_down_below_what_a_spent_allowance_leaves(tmp_path):
    result = with_an_allowance(tmp_path, allowed=20, ceiling=50, left=0).make("status", *HERE)
    assert result.returncode == 2 and "less than half its speed" in result.stdout, result.stdout + result.stderr


def test_status_says_why_nothing_is_asked_when_what_is_left_cannot_be_written(tmp_path):
    cluster = with_an_allowance(tmp_path, allowed=0, ceiling=200, left=5000)
    page = tmp_path / "page"
    page.write_text(page.read_text() + "job_details_allowance_unwritable 1\n")
    result = cluster.make("status", *HERE)
    assert result.returncode == 2 and "cannot write down what is left of its allowance" in result.stdout, result.stdout + result.stderr
    assert "less than half its speed" not in result.stdout, "one reason, the right one"


def test_status_says_nothing_of_an_allowance_with_a_mean_of_0(tmp_path):
    cluster = with_an_allowance(tmp_path, allowed=0, ceiling=0, left="NaN")
    page = tmp_path / "page"
    page.write_text(page.read_text().replace("mean_limit_requests_per_second 60", "mean_limit_requests_per_second 0"))
    result = cluster.make("status", *HERE)
    assert result.returncode == 0 and "on average over a day" not in result.stdout, result.stdout + result.stderr


def test_status_takes_a_quiet_hour_after_a_slow_one_for_what_it_is(tmp_path):
    """Half speed or less and nothing to ask: only answers make it faster again, and there are none. As the alert."""
    cluster = Cluster(tmp_path)
    page = tmp_path / "page"
    page.write_text(re.sub(r"(job_details_jobs_waiting\{[^}]*\}) \d+", r"\1 0", PAGE.format(allowed=30.0, trace=0)))
    result = cluster.make("status", *HERE)
    assert result.returncode == 0 and "All is well." in result.stdout, result.stdout + result.stderr
    page.write_text(page.read_text().replace('jobs_waiting{kind="trace",backlog="true"} 0', 'jobs_waiting{kind="trace",backlog="true"} 1'))
    result = cluster.make("status", *HERE)
    assert result.returncode == 2 and "less than half its speed" in result.stdout, "one job that waits is enough: " + result.stdout


def test_status_does_not_take_a_missing_number_for_a_good_one(tmp_path):
    lines = PAGE.format(allowed=120, trace=300).splitlines()
    for missing in lines:
        cluster = Cluster(tmp_path)
        (tmp_path / "page").write_text("\n".join(line for line in lines if line != missing))
        result = cluster.make("status", *HERE)
        assert result.returncode == 2 and f"there is no metric {missing.split()[0]}" in result.stderr, missing


def test_status_shows_each_pod_of_the_new_collector(tmp_path):
    result = Cluster(tmp_path, collector="jobs-collector").make("status", *HERE)
    assert result.returncode == 0, result.stdout + result.stderr
    for pod in ("one", "two"):
        assert re.search(f"  {pod}: last change heard \\d+ s ago; 7 wait, the oldest for 0 s; 0 dropped and 1 other proxies", result.stdout), result.stdout


@pytest.mark.parametrize(
    "pods, says",
    [
        ({"one": {}, "two": {"heard": 500}}, r"two has heard nothing for \d+ s, while another one hears: delete that pod"),
        ({"one": {"heard": None, "started": 500}, "two": {}}, r"one has heard nothing for \d+ s, while another"),
        ({"one": {"heard": 500}, "two": {"heard": 500}}, r"one has heard nothing for \d+ s, and no other one hears"),
        ({"one": {}, "two": {"waiting": 90000, "oldest": 400.5}}, "two cannot write: changes have waited for 400 s"),
        ({"one": {}, "two": None}, "two does not answer"),
    ],
    ids=["one deaf", "one deaf from the start", "both deaf", "one cannot write", "one does not answer"],
)
def test_status_judges_each_pod_of_the_new_collector(tmp_path, pods, says):
    result = Cluster(tmp_path, collector="jobs-collector", pods=pods).make("status", *HERE)
    assert result.returncode == 2 and re.search(says, result.stdout), result.stdout + result.stderr


@pytest.mark.parametrize(
    "state, says",
    [
        ("|ContainerCreating|false|0", "two: is starting"),
        ("||false|0", "two: is starting, and does not answer yet"),
        ("2026-12-25T07:00:00Z||true|0", "two: is ending"),
    ],
    ids=["created", "just up", "taken away"],
)
def test_status_takes_a_rollout_for_no_fault(tmp_path, state, says):
    result = Cluster(tmp_path, collector="jobs-collector", pods={"one": {}, "two": None}, states={"two": state}).make("status", *HERE)
    assert result.returncode == 0 and says in result.stdout and "All is well." in result.stdout, result.stdout + result.stderr


@pytest.mark.parametrize(
    "state, says",
    [
        ("|ImagePullBackOff|false|0", "two does not run: ImagePullBackOff"),
        ("|CrashLoopBackOff|false|3", "two does not run: CrashLoopBackOff"),
        ("||false|2", "two does not answer"),
        ("||true|0", "two does not answer"),
        ("|||", "two has found no node yet"),
    ],
    ids=["no image", "ends again and again", "up after restarts", "was ready", "no node"],
)
def test_status_takes_a_pod_that_does_not_come_up_for_a_fault(tmp_path, state, says):
    result = Cluster(tmp_path, collector="jobs-collector", pods={"one": {}, "two": None}, states={"two": state}).make("status", *HERE)
    assert result.returncode == 2 and says in result.stdout, result.stdout + result.stderr


def test_status_wants_somebody_to_hear_while_one_is_starting(tmp_path):
    creating = {"two": "|ContainerCreating|false|0"}
    for one in ({"heard": 500}, {"heard": None, "started": 20}):
        result = Cluster(tmp_path, collector="jobs-collector", pods={"one": one, "two": None}, states=creating).make("status", *HERE)
        assert result.returncode == 2 and "two is only starting, and no other one hears" in result.stdout, result.stdout


def test_status_gives_a_pod_that_has_just_started_time_to_hear(tmp_path):
    pods = {"one": {}, "two": {"heard": None, "started": 20}}
    result = Cluster(tmp_path, collector="jobs-collector", pods=pods).make("status", *HERE)
    assert result.returncode == 0 and re.search("two: no change heard since its start \\d+ s ago", result.stdout), result.stdout


def test_status_without_mlclient_asks_the_database_from_the_fetchers_pod(tmp_path):
    cluster = Cluster(tmp_path, mlclient="", collector="jobs-collector")
    result = cluster.make("status", *HERE)
    assert result.returncode == 0, result.stdout + result.stderr
    assert "newest report 1 s ago; 12345 jobs" in result.stdout
    asked = [c for c in cluster.kubectl.calls if "psql" in c]
    assert asked and all(c.startswith("--context=ours exec --stdin --namespace=jobs deployment/job-details-fetcher --container=ask -- ") for c in asked)


def test_status_without_mlclient_names_the_new_collectors_runbook_when_nobody_writes_job_info(tmp_path):
    result = Cluster(tmp_path, mlclient="", collector="jobs-collector", newest="61|0").make("status", *HERE)
    assert result.returncode == 2 and "nobody has written a report into job_info for 61 s: docs/operations/collector.md" in result.stdout, result.stdout


def test_status_sees_a_pod_of_the_new_collector_that_cannot_write_job_info(tmp_path):
    cluster = Cluster(tmp_path, collector="jobs-collector")
    with (tmp_path / "page-one").open("a") as page:
        page.write("jobs_collector_job_info_jobs_owed 17\n")
    with (tmp_path / "page-two").open("a") as page:
        page.write("jobs_collector_job_info_jobs_owed 0\n")
    result = cluster.make("status", *HERE)
    assert result.returncode == 2 and "one cannot write job_info: 17 jobs wait for it" in result.stdout, result.stdout
    assert "two cannot write" not in result.stdout


def test_names_of_an_installation_without_the_chart(tmp_path):
    cluster = Cluster(tmp_path, labels=False)
    result = cluster.make("status", *HERE, "MLCLIENT=mlclient", "FETCHER=job-details-fetcher")
    assert result.returncode == 0, result.stdout + result.stderr
    result = cluster.make("status", *HERE, "MLCLIENT=mlclient", "FETCHER=mistyped")
    assert result.returncode == 2 and "no Deployment mistyped here" in result.stderr


def test_several_releases_have_to_be_told_apart(tmp_path):
    cluster = Cluster(tmp_path)
    StandIn(
        cluster.bin,
        "kubectl",
        {"'config '*": "echo x", "*instance=one*": "echo deployment.apps/one-fetcher", "*'--output=name '*": "printf 'deployment.apps/a\\ndeployment.apps/b\\n'", "*": "echo ok"},
    )
    result = cluster.make("logs", "PART=fetcher", *HERE)
    assert result.returncode == 2 and "RELEASE=" in result.stderr
    assert cluster.make("logs", "PART=fetcher", *HERE, "RELEASE=one").returncode == 0


def test_a_broken_answer_is_not_taken_for_a_good_one(tmp_path):
    """The database, the metrics, the look for the stop file: none of them may fail unseen."""
    for broken in ("*' psql '*", "*' curl '*", "*' -- sh -c '*", "*' get pods '*"):
        cluster = Cluster(tmp_path)
        program = cluster.bin / "kubectl"
        program.write_text(program.read_text().replace('case "$*" in\n', f'case "$*" in\n  {broken}) echo broken >&2; exit 1 ;;\n', 1))
        result = cluster.make("status", *HERE)
        assert result.returncode == 2 and "All is well" not in result.stdout, broken


def test_the_database_is_only_read_and_not_for_ever(tmp_path):
    cluster = Cluster(tmp_path)
    assert cluster.make("verify", *HERE, "DB_TIMEOUT=30s").returncode == 0
    asked = [c for c in cluster.kubectl.calls if "psql" in c]
    assert len(asked) == 11
    for call in asked:
        assert call.startswith("--context=ours exec --stdin --namespace=jobs deployment/job-details-fetcher --container=ask -- ")
        assert "statement_timeout=30s" in call and "default_transaction_read_only=on" in call and "TimeZone=UTC" in call


def test_status_is_not_well_where_there_is_no_pod_to_ask_the_database_from(tmp_path):
    """By the rows in the database, or not at all: a status that has not looked does not say that all is well."""
    cluster = Cluster(tmp_path, labels=False)
    result = cluster.make("status", *HERE, "MLCLIENT=mlclient")
    assert result.returncode == 2 and "the database is not looked at" in result.stdout, result.stdout + result.stderr
    assert not [c for c in cluster.kubectl.calls if "psql" in c]


def test_the_database_can_be_asked_in_its_own_pod(tmp_path):
    cluster = Cluster(tmp_path, mlclient="", labels=False)
    assert "DB_POD=" in cluster.make("verify", *HERE).stderr
    result = cluster.make("verify", *HERE, "DB_POD=db-1", "DB_NAMESPACE=databases", "DB_NAME=jobs")
    assert result.returncode == 0, result.stderr
    assert any("exec --stdin --namespace=databases db-1 --container=postgres -- " in c and "--dbname=jobs" in c for c in cluster.kubectl.calls)


def test_counts_puts_nothing_but_the_csv_on_standard_output_and_hands_the_settings_to_psql_as_variables(tmp_path):
    cluster = Cluster(tmp_path)
    result = cluster.make("counts", *HERE, "SINCE=2026-12-01 12:00", "SITE=*", "RESOLUTION=1h")
    assert result.returncode == 0 and result.stdout == "at,site,running_jobs\n" and "Cluster https://cluster.example:6443" in result.stderr, result.stderr
    (asked,) = [c for c in cluster.kubectl.calls if "psql" in c]
    assert "default_transaction_read_only=on" in asked and "statement_timeout=120s" in asked
    assert asked.endswith(" --set=counts=job_counts_hourly --set=back=7 days --set=since=2026-12-01 12:00 --set=until= --set=site=* --file=-"), asked


@pytest.mark.parametrize("resolution, relation", [((), "job_counts"), (("RESOLUTION=2m",), "job_counts"), (("RESOLUTION=1d",), "job_counts_daily")])
def test_counts_are_those_of_all_jobs_unless_told_otherwise(tmp_path, resolution, relation):
    cluster = Cluster(tmp_path)
    assert cluster.make("counts", *HERE, *resolution, SITE="somebody's", SINCE="of the environment").returncode == 0
    (asked,) = [c for c in cluster.kubectl.calls if "psql" in c]
    assert f"--set=counts={relation} " in asked and asked.endswith("--set=since= --set=until= --set=site=(all jobs) --file=-"), asked


def test_counts_refuses_another_resolution_before_it_asks_anything(tmp_path):
    cluster = Cluster(tmp_path)
    result = cluster.make("counts", *HERE, "RESOLUTION=5m")
    assert result.returncode == 2 and "RESOLUTION= is 2m, 1h or 1d" in result.stderr and cluster.kubectl.calls == []


def test_verify_says_how_complete_the_jobs_are(tmp_path):
    result = Cluster(tmp_path).make("verify", *HERE)
    assert result.returncode == 0 and "Of 1000 jobs" in result.stdout and "99.7 %  of those that ended have their trace" in result.stdout


@pytest.mark.parametrize(
    "trouble, says",
    [
        ({"complete": "1000|100.0|99.9|99.8|20.0|94.9"}, "only 94.9% of those that ended have their trace, less than 95%"),
        ({"complete": "0|||||"}, "nobody writes reports"),
        ({"wrong": "7"}, "7 jobs were submitted after they started"),
    ],
)
def test_verify_fails_when_too_much_is_missing(tmp_path, trouble, says):
    result = Cluster(tmp_path, **trouble).make("verify", *HERE)
    assert result.returncode == 2 and says in result.stdout, result.stdout + result.stderr


def test_verify_takes_another_minimum(tmp_path):
    cluster = Cluster(tmp_path, complete="1000|90.0|90.0|90.0|20.0|90.0")
    assert cluster.make("verify", *HERE).returncode == 2
    assert cluster.make("verify", *HERE, "MINIMUM=90").returncode == 0


def test_verify_counts_the_jobs_that_are_asked_about_no_more_without_an_end(tmp_path):
    result = Cluster(tmp_path, without_end="42").make("verify", *HERE)
    assert result.returncode == 0 and "nobody asks about them any more: 42" in result.stdout, result.stdout


def test_verify_names_the_computing_elements_that_have_no_sites_name(tmp_path):
    result = Cluster(tmp_path).make("verify", *HERE)
    assert result.returncode == 0 and "so that job_info.site is NULL: 0\n" in result.stdout, result.stdout
    result = Cluster(tmp_path, unnamed=["ALICE::New::ARC|12", "ALICE::Other::LCG|3"]).make("verify", *HERE)
    assert result.returncode == 0 and "so that job_info.site is NULL: 15\n      12  ALICE::New::ARC\n       3  ALICE::Other::LCG\n" in result.stdout, result.stdout


def test_verify_says_how_many_traces_have_their_row_of_trace_usage(tmp_path):
    result = Cluster(tmp_path, usage="950|99.4|1.2").make("verify", *HERE)
    said = "Of 950 traces read in the last day, 99.4 % have their row in trace_usage; 1.2 % of those rows hold no line"
    assert result.returncode == 0 and said in result.stdout, result.stdout + result.stderr
    result = Cluster(tmp_path, usage="0||").make("verify", *HERE)
    assert result.returncode == 0 and "Of 0 traces read in the last day, - % have their row in trace_usage; - %" in result.stdout, result.stdout + result.stderr


def test_verify_goes_on_where_there_is_no_table_trace_usage(tmp_path):
    cluster = Cluster(tmp_path, usage_table="f")
    result = cluster.make("verify", *HERE)
    assert result.returncode == 0 and "There is no table trace_usage here" in result.stdout and "Submit times that cannot be" in result.stdout, result.stdout + result.stderr
    assert "Of 950 traces" not in result.stdout


def test_verify_says_how_well_the_texts_of_the_traces_pack(tmp_path):
    result = Cluster(tmp_path, text="900|99.4|2|1150|1121").make("verify", *HERE)
    said = "Of 900 traces read in the last day, 99.4 % have their text; packed with dictionary 2 one takes 1150 bytes in the mean, 1121 when that was made\n"
    assert result.returncode == 0 and said in result.stdout, result.stdout + result.stderr
    # a quarter more: CERN's texts have changed
    result = Cluster(tmp_path, text="900|99.4|2|1402|1121").make("verify", *HERE)
    assert result.returncode == 0 and "1121 when that was made: a new dictionary is due" in result.stdout, result.stdout
    for text in ("900|0.0|2||1121", "0||2||", "900|99.4|2|5000|"):
        result = Cluster(tmp_path, text=text).make("verify", *HERE)
        assert result.returncode == 0 and "is due" not in result.stdout and "All is well." in result.stdout, result.stdout + result.stderr
    result = Cluster(tmp_path, text="900|0.0|||").make("verify", *HERE)
    assert result.returncode == 0 and "no dictionary yet, so no text is kept: make trace-text-dictionary" in result.stdout, result.stdout
    result = Cluster(tmp_path, text_table="f").make("verify", *HERE)
    assert result.returncode == 0 and "trace_text" not in result.stdout, result.stdout


def test_the_text_of_a_job_goes_to_standard_output_and_only_it(tmp_path):
    result = Cluster(tmp_path).make("trace-text", *HERE, "JOB=3500000000")
    assert result.returncode == 0 and result.stdout == "a made-up text\n", result.stdout + result.stderr


@pytest.mark.parametrize("job", ["", "1;reboot", "-1", "x"])
def test_a_job_is_a_number(tmp_path, job):
    cluster = Cluster(tmp_path)
    result = cluster.make("trace-text", *HERE, f"JOB={job}")
    assert result.returncode == 2 and "JOB= is the number of a job" in result.stderr and cluster.kubectl.calls == []


def test_a_dry_run_writes_nothing_and_needs_no_word(tmp_path):
    cluster = Cluster(tmp_path)
    result = cluster.make("trace-text-dictionary", *HERE, "DRY=1")
    assert result.returncode == 0 and "writes nothing" in result.stdout, result.stdout + result.stderr
    assert [c for c in cluster.kubectl.calls if "TextTool dictionary" in c][-1].endswith(" sh 2000 30 dry") and cluster.changes == []
    # the cluster on the command line all the same: it runs a program there
    assert cluster.make("trace-text-dictionary", "NAMESPACE=jobs", "DRY=1", CONTEXT="theirs").returncode == 2


@pytest.mark.parametrize("word", ["yes", "true", "0", "1 "])
def test_a_word_for_a_dry_run_that_is_not_understood_makes_nothing(tmp_path, word):
    cluster = Cluster(tmp_path)
    result = cluster.make("trace-text-dictionary", *HERE, "CONFIRM=yes", f"DRY={word}")
    assert result.returncode == 2 and "DRY= is 1 or nothing" in result.stderr and cluster.kubectl.calls == []


def test_a_dictionary_is_made_of_as_many_texts_as_asked(tmp_path):
    cluster = Cluster(tmp_path)
    assert cluster.make("trace-text-dictionary", *HERE, "CONFIRM=yes").returncode == 0
    assert cluster.changes[-1].endswith(" sh 2000 30"), cluster.changes
    assert cluster.make("trace-text-dictionary", *HERE, "CONFIRM=yes", "TEXTS=3000", "MINUTES=5").returncode == 0
    assert cluster.changes[-1].endswith(" sh 3000 5"), cluster.changes
    result = cluster.make("trace-text-dictionary", *HERE, "CONFIRM=yes", "TEXTS=9")
    assert result.returncode == 2 and "TEXTS=" in result.stderr


def test_verify_says_how_often_cerns_queue_fills_what_it_says_of_a_job(tmp_path):
    result = Cluster(tmp_path).make("verify", *HERE)
    said = (
        "Of 900 jobs of the last day that ended, 100.0 % have had a status written with what CERN's queue says of them. "
        "Of all: 9.5 % resubmitted, 7.0 % with an error code, 0.0 % with a priority, 100.0 % with a price"
    )
    assert result.returncode == 0 and said in result.stdout, result.stdout + result.stderr
    result = Cluster(tmp_path, queue="0|||||").make("verify", *HERE)
    assert result.returncode == 0 and "Of 0 jobs of the last day that ended, - % have had a status written" in result.stdout, result.stdout + result.stderr


def test_verify_goes_on_where_job_info_has_no_columns_for_what_the_queue_says(tmp_path):
    cluster = Cluster(tmp_path, queue_columns="f")
    result = cluster.make("verify", *HERE)
    assert result.returncode == 0 and "job_info has no columns here" in result.stdout and "Submit times that cannot be" in result.stdout, result.stdout + result.stderr


def test_verify_says_how_many_traces_are_of_an_earlier_run(tmp_path):
    result = Cluster(tmp_path, earlier="900|1.21").make("verify", *HERE)
    assert result.returncode == 0 and "Of 900 DONE jobs of the last day with a trace, 1.21 % have one that ended more than an hour before" in result.stdout, result.stdout


def test_the_traces_that_may_be_out_of_date_are_listed_and_nothing_else_is_on_standard_output(tmp_path):
    cluster = Cluster(tmp_path)
    result = cluster.make("traces-out-of-date", *HERE)
    assert result.returncode == 0 and result.stdout == "101\n102\n" and "Cluster https://cluster.example:6443" in result.stderr, result.stderr
    (asked,) = [c for c in cluster.kubectl.calls if "psql" in c]
    assert "default_transaction_read_only=on" in asked


def test_the_brake(tmp_path):
    cluster = Cluster(tmp_path)
    assert cluster.make("fetcher-stop", *HERE, "CONFIRM=yes").returncode == 0
    assert (cluster.state / "stop").exists()
    assert cluster.make("fetcher-go", *HERE, "CONFIRM=yes").returncode == 0
    assert not (cluster.state / "stop").exists()


def test_a_brake_that_does_not_hold_is_a_failure(tmp_path):
    cluster = Cluster(tmp_path)
    cluster.state.chmod(0o500)
    result = cluster.make("fetcher-stop", *HERE, "CONFIRM=yes")
    cluster.state.chmod(0o700)
    assert result.returncode == 2 and "Stopped" not in result.stdout


def test_logs_are_those_of_every_pod(tmp_path):
    cluster = Cluster(tmp_path)
    assert cluster.make("logs", "PART=mlclient", *HERE, "TAIL=5", "FOLLOW=yes").returncode == 0
    assert cluster.kubectl.calls[-1] == "--context=ours --namespace=jobs logs --selector=app=mlclient --container=client --prefix --tail=5 --follow"
    assert "PART= is mlclient, collector or fetcher" in cluster.make("logs", *HERE).stderr


def openssl(*arguments):
    subprocess.run(["openssl", *map(str, arguments)], check=True, capture_output=True)


def identity(directory: Path, days: int = 365, subject: str = "/O=test/CN=nobody") -> dict[str, Path]:
    directory.mkdir()
    files = {"CERTIFICATE": directory / "usercert.pem", "KEY": directory / "userkey.pem", "PASSPHRASE_FILE": directory / "phrase"}
    files["PASSPHRASE_FILE"].write_text("only for this test")
    openssl(
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-days",
        days,
        "-subj",
        subject,
        "-keyout",
        files["KEY"],
        "-out",
        files["CERTIFICATE"],
        "-passout",
        f"file:{files['PASSPHRASE_FILE']}",
    )
    return files


def in_the_pods(cluster: Cluster, held: Path, used: Path) -> None:
    """The certificate that the Secret holds and the one the programs have read, where the pods have them."""
    program = cluster.bin / "kubectl"
    script = f"""  *' -- sh -c '*usercert.pem*)
    while [ "$1" != -- ]; do shift; done; shift
    exec "${{@:1:4}}" {shlex.quote(str(held))} {shlex.quote(str(used))} ;;
"""
    program.write_text(program.read_text().replace('case "$*" in\n', 'case "$*" in\n' + script, 1))


def test_certificate_says_how_long(tmp_path):
    cluster, one = Cluster(tmp_path), identity(tmp_path / "one")
    in_the_pods(cluster, one["CERTIFICATE"], one["CERTIFICATE"])
    result = cluster.make("certificate", *HERE)
    assert result.returncode == 0, result.stdout + result.stderr
    assert len(re.findall("valid for 36[45] more days", result.stdout)) == 2 and "nobody" not in result.stdout, "not the name in it"


def test_certificate_fails_a_month_before_the_end(tmp_path):
    cluster, one = Cluster(tmp_path), identity(tmp_path / "one", days=20)
    in_the_pods(cluster, one["CERTIFICATE"], one["CERTIFICATE"])
    result = cluster.make("certificate", *HERE)
    assert result.returncode == 2 and re.search("ends in (19|20) days", result.stdout)
    assert cluster.make("certificate", *HERE, "DAYS=10").returncode == 0


def test_certificate_notices_a_program_that_has_not_been_restarted(tmp_path):
    cluster, new, old = Cluster(tmp_path), identity(tmp_path / "new"), identity(tmp_path / "old")
    in_the_pods(cluster, new["CERTIFICATE"], old["CERTIFICATE"])
    result = cluster.make("certificate", *HERE)
    assert result.returncode == 2 and "make fetcher-restart" in result.stdout and "make mlclient-restart" in result.stdout


def test_certificate_of_a_file(tmp_path):
    cluster, one = Cluster(tmp_path), identity(tmp_path / "one", days=20)
    assert cluster.make("certificate", f"FILE={one['CERTIFICATE']}").returncode == 2
    assert cluster.make("certificate", f"FILE={one['CERTIFICATE']}", "DAYS=10").returncode == 0
    assert cluster.make("certificate", f"FILE={one['KEY']}").returncode == 2
    assert cluster.kubectl.calls == []


def with_secret(cluster: Cluster, held: Path, owner="", keys="pem-passphrase usercert.pem userkey.pem ") -> Path:
    """A Secret `grid`, and where what is patched into it ends up."""
    patched = cluster.bin / "patched.json"
    StandIn(cluster.bin, "kubectl", {
        "'config '*": "echo https://cluster.example:6443",
        "*'get secret grid --output=go-template'*": f"printf '%s' '{owner}|{keys}'",
        "*'get secret grid '*jsonpath*": f"base64 < {held}",
        "'create secret '*--dry-run=client*": "echo '{\"data\":{}}'",
        "*' patch secret grid '*": f"cat > {patched}",
        "*": "exit 1",
    })  # fmt: skip
    return patched


def renew(cluster, files, *more):
    return cluster.make("certificate-renew", *HERE, "SECRET=grid", *(f"{k}={v}" for k, v in files.items()), *more)


def test_certificate_renew(tmp_path):
    cluster, new, old = Cluster(tmp_path), identity(tmp_path / "new"), identity(tmp_path / "old")
    patched = with_secret(cluster, old["CERTIFICATE"])
    result = renew(cluster, new)
    assert result.returncode == 2 and "CONFIRM=yes" in result.stderr and not patched.exists()
    result = renew(cluster, new, "CONFIRM=yes")
    assert result.returncode == 0, result.stderr
    assert patched.exists() and "make fetcher-restart" in result.stdout
    said = result.stdout + result.stderr + "".join(cluster.kubectl.calls)
    assert "only for this test" not in said and "nobody" not in said and "BEGIN" not in said


def test_certificate_renew_refuses_what_does_not_belong_together(tmp_path):
    cluster, new, old = Cluster(tmp_path), identity(tmp_path / "new"), identity(tmp_path / "old")
    patched = with_secret(cluster, old["CERTIFICATE"])
    newline, wrong = tmp_path / "newline", tmp_path / "wrong"
    newline.write_text("only for this test\n")
    wrong.write_text("something else")
    ends_soon, somebody = identity(tmp_path / "soon", days=3), identity(tmp_path / "somebody", subject="/O=test/CN=somebody else")
    for files, says in (
        ({**new, "KEY": old["KEY"]}, "is not the key of"),
        ({**new, "PASSPHRASE_FILE": wrong}, "does not open"),
        ({**new, "PASSPHRASE_FILE": newline}, "ends with a newline"),
        ({**new, "PASSPHRASE_FILE": "the passphrase itself"}, "PASSPHRASE_FILE= has to be a file"),
        (ends_soon, "is it the old one?"),
        (somebody, "for another name"),
    ):
        result = renew(cluster, files, "CONFIRM=yes")
        assert result.returncode == 2 and says in result.stderr, (says, result.stderr)
        assert "the passphrase itself" not in result.stdout + result.stderr and "somebody else" not in result.stdout + result.stderr
    assert not patched.exists()


def test_certificate_renew_refuses_a_secret_that_something_else_fills(tmp_path):
    cluster, new = Cluster(tmp_path), identity(tmp_path / "new")
    patched = with_secret(cluster, new["CERTIFICATE"], owner="ExternalSecret/grid ")
    assert "filled by ExternalSecret/grid" in renew(cluster, new, "CONFIRM=yes").stderr
    patched = with_secret(cluster, new["CERTIFICATE"], keys="something usercert.pem ")
    assert "has other keys" in renew(cluster, new, "CONFIRM=yes").stderr
    assert "name the cluster on the command line" in cluster.make("certificate-renew", "NAMESPACE=jobs", "SECRET=grid", *(f"{k}={v}" for k, v in new.items()), "CONFIRM=yes").stderr
    assert not patched.exists()


def test_image_public_asks_without_a_login(tmp_path):
    docker = StandIn(tmp_path / "bin", "docker", {"*manifest*1.2.3": "echo {}", "*": "exit 1"})
    assert make(REPO, tmp_path / "bin", "image-public", "VERSION=1.2.3").returncode == 0
    assert "--config" in docker.calls[0] and "ghcr.io/agh-alice/cern-jobs-collector:1.2.3" in docker.calls[0]
    assert make(REPO, tmp_path / "bin", "image-public", "VERSION=9").returncode == 2
