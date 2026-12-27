"""The Makefile and the scripts behind it."""

from __future__ import annotations

import os
import random
import re
import shutil
import string
import subprocess

import pytest
import yaml
from stand_in import REPO, StandIn, make

MAKEFILE = (REPO / "Makefile").read_text()
TARGETS = re.findall(r"^\.PHONY: (\S+)$", MAKEFILE, re.MULTILINE)


def test_make_alone_lists_every_target(tmp_path):
    result = make(REPO, tmp_path)
    assert result.returncode == 0
    assert re.findall(r"^  ([a-z-]+) +\S", result.stdout, re.MULTILINE) == TARGETS


def test_the_workflows_call_targets_and_nothing_else():
    for file in (REPO / ".github/workflows").glob("*.yaml"):
        for name, job in yaml.safe_load(file.read_text())["jobs"].items():
            for step in job["steps"]:
                assert "run" not in step or re.fullmatch(r"make [^\n;&|]+", step["run"]), f"{file.name}, {name}: {step}"


@pytest.fixture
def copy(tmp_path):
    """The Makefile, its scripts and the chart in a repository of their own, with one commit, which is on main of a "GitHub"
    in the next directory."""
    there = tmp_path / "repository"
    there.mkdir()
    for file in ("Makefile", ".gitignore"):
        shutil.copy(REPO / file, there)
    for directory in ("scripts", "charts"):
        shutil.copytree(REPO / directory, there / directory)
    git(tmp_path, "init", "--quiet", "--bare", "github")
    git(there, "init", "--quiet", "--initial-branch", "main")
    git(there, "remote", "add", "origin", str(tmp_path / "github"))
    committed(there)
    git(there, "push", "--quiet", "origin", "main")
    return there


def git(directory, *command) -> str:
    settings = [a for s in ("user.name=test", "user.email=test@example.org", "commit.gpgsign=false", "tag.gpgsign=false") for a in ("-c", s)]
    return subprocess.run(["git", *settings, *command], cwd=directory, check=True, capture_output=True, text=True).stdout.strip()


def committed(repository) -> None:
    git(repository, "add", ".")
    git(repository, "commit", "--quiet", "-m", "a change")


def commit(repository) -> str:
    return git(repository, "rev-parse", "HEAD")


def docker(tmp_path, revision, there="", registry="") -> StandIn:
    """`there`: the commit that the image in the registry is made of, if there is one; `registry`: its answer if it has none."""
    return StandIn(tmp_path / "bin", "docker", {
        "'manifest inspect '*": "echo {}" if there else f"echo '{registry or 'manifest unknown'}' >&2; exit 1",
        "'image inspect --format {{index '*registry.example*": f"echo '{there}'",
        "'image inspect --format {{index '*": f"echo '{revision}'",
        "'image inspect --format {{range '*": "for name in other.example/x registry.example/{collector,we/cern-jobs-collector}; do echo $name@sha256:2; done",
    })  # fmt: skip


def changes(calls: list[str]) -> list[str]:
    return [c for c in calls if not c.startswith(("image inspect", "manifest inspect", "pull "))]


PUSH = ("push", "IMAGE=mine:1", "REPOSITORY=registry.example/collector", "VERSION=1.2.3")


def test_push_says_what_it_would_do_and_does_nothing(copy, tmp_path):
    fake = docker(tmp_path, commit(copy))
    # a CONFIRM that is left over in the environment is nobody's word
    for environment in ({}, {"CONFIRM": "yes"}):
        result = make(copy, tmp_path / "bin", *PUSH, **environment)
        assert result.returncode == 2, "not done must not look like done"
        assert "mine:1" in result.stdout and "registry.example/collector:1.2.3" in result.stdout and "CONFIRM=yes" in result.stderr
    assert changes(fake.calls) == []


def test_push_pushes_and_names_the_digest(copy, tmp_path):
    fake = docker(tmp_path, commit(copy))
    result = make(copy, tmp_path / "bin", *PUSH, "CONFIRM=yes")
    assert result.returncode == 0, result.stderr
    small = ["tag mine:1-collector registry.example/collector:1.2.3-collector", "push registry.example/collector:1.2.3-collector"]
    assert changes(fake.calls) == [*small, "tag mine:1 registry.example/collector:1.2.3", "push registry.example/collector:1.2.3"]
    assert result.stdout.splitlines()[-1] == "registry.example/collector@sha256:2"


def test_push_refuses_what_is_in_no_commit_on_github(copy, tmp_path):
    ours = commit(copy)
    for revision, says in ((f"{ours}-changed", "not made of a commit"), ("", "not made of a commit"), ("0" * 40, "on no branch")):
        fake = docker(tmp_path, revision)
        result = make(copy, tmp_path / "bin", *PUSH, "CONFIRM=yes")
        assert result.returncode == 2 and says in result.stderr, (revision, result.stderr)
        assert changes(fake.calls) == []


def test_push_never_gives_a_tag_twice(copy, tmp_path):
    ours = commit(copy)
    fake = docker(tmp_path, ours, there="f" * 40)
    result = make(copy, tmp_path / "bin", *PUSH, "CONFIRM=yes")
    assert result.returncode == 2 and "take another version" in result.stderr and changes(fake.calls) == []
    fake = docker(tmp_path, ours, there=ours)
    result = make(copy, tmp_path / "bin", *PUSH)
    assert result.returncode == 0 and "nothing to do" in result.stdout and changes(fake.calls) == []
    assert result.stdout.splitlines()[-1] == "registry.example/collector@sha256:2"


def test_push_does_not_take_a_registry_that_is_away_for_an_empty_one(copy, tmp_path):
    fake = docker(tmp_path, commit(copy), registry="dial tcp: i/o timeout")
    result = make(copy, tmp_path / "bin", *PUSH, "CONFIRM=yes")
    assert result.returncode == 2 and "i/o timeout" in result.stderr and changes(fake.calls) == []


def test_push_needs_a_tag(copy, tmp_path):
    fake = docker(tmp_path, commit(copy))
    for version in ("", "1.2 3", "../x"):
        result = make(copy, tmp_path / "bin", "push", f"VERSION={version}", "CONFIRM=yes")
        assert result.returncode == 2 and "VERSION=" in result.stderr
    assert fake.calls == []


def test_the_image_knows_its_commit(copy, tmp_path):
    fake = docker(tmp_path, "")
    assert make(copy, tmp_path / "bin", "build", "IMAGE=mine:1").returncode == 0
    (copy / "src").mkdir()
    (copy / "src/New.java").touch()  # not in Git, but it would be in the image
    assert make(copy, tmp_path / "bin", "build", "IMAGE=mine:1").returncode == 0
    # each time both images, the large one and the collector's own
    assert [re.search(r"image\.revision=(\S+)", call)[1] for call in fake.calls] == [commit(copy)] * 2 + [commit(copy) + "-changed"] * 2
    assert ["--target collector --tag mine:1-collector" in call for call in fake.calls] == [False, True] * 2


def test_no_target_hides_a_failure(copy, tmp_path):
    StandIn(tmp_path / "bin", "docker", {"*": "exit 1"})
    assert make(copy, tmp_path / "bin", "build").returncode == 2
    assert make(copy, tmp_path / "bin", *PUSH, "CONFIRM=yes").returncode == 2


RELEASE = ("release", "IMAGE=mine:1", "REGISTRY=registry.example/we")


def registry(copy, pull="echo 'not found' >&2; exit 1", push="") -> StandIn:
    """helm where the Makefile puts its own: it really packs, and pulls and pushes nothing."""
    return StandIn(copy / "build/bin", "helm", {"'package '*": f'"{REPO}/build/bin/helm" "$@"', "'pull '*": pull, "'push '*": push or "true"})


PULL = "pull oci://registry.example/we/charts/cern-jobs-collector --version 1.2.3 --destination "


@pytest.fixture
def ready(copy, tmp_path):
    """Version 1.2.3 on main, with stand-ins for docker and helm: helm where the Makefile puts its own."""
    chart = copy / "charts/cern-jobs-collector/Chart.yaml"
    chart.write_text(re.sub(r'(?m)^(version: |appVersion: ")[^"\n]+', r"\g<1>1.2.3", chart.read_text()))
    committed(copy)
    git(copy, "push", "--quiet", "origin", "main")
    return copy, docker(tmp_path, commit(copy)), registry(copy)


def tags(tmp_path) -> str:
    return git(tmp_path / "github", "tag", "--list")


def test_release_says_what_it_would_do_and_does_nothing(ready, tmp_path):
    copy, fake, helm = ready
    result = make(copy, tmp_path / "bin", *RELEASE, "VERSION=1.2.3")
    assert result.returncode == 2 and "CONFIRM=yes" in result.stderr
    for what in (
        "registry.example/we/cern-jobs-collector:1.2.3",
        "registry.example/we/cern-jobs-collector:1.2.3-collector",
        "oci://registry.example/we/charts/cern-jobs-collector:1.2.3",
        "v1.2.3",
        commit(copy),
    ):
        assert what in result.stdout
    assert (fake.calls, helm.calls, tags(tmp_path)) == ([], [], "")


def as_the_workflow() -> dict[str, str]:
    """Who makes the tag there."""
    (step,) = [s for s in yaml.safe_load((REPO / ".github/workflows/release.yaml").read_text())["jobs"]["release"]["steps"] if "run" in s]
    return {name: value for name, value in step["env"].items() if name.startswith("GIT_")}


def test_release_pushes_image_and_chart_and_then_the_tag(ready, tmp_path):
    copy, fake, helm = ready
    result = make(copy, tmp_path / "bin", *RELEASE, "VERSION=1.2.3", "CONFIRM=yes", **as_the_workflow())
    assert result.returncode == 0, result.stderr
    assert [c.split()[0] for c in changes(fake.calls)] == ["build", "build", "tag", "push", "tag", "push"]
    assert changes(fake.calls)[-1] == "push registry.example/we/cern-jobs-collector:1.2.3"
    packs, asks, pushes = helm.calls
    assert packs == "package charts/cern-jobs-collector --destination build" and asks.startswith(PULL)
    # the image has the name that Helm would give the chart
    assert pushes == "push build/cern-jobs-collector-1.2.3.tgz oci://registry.example/we/charts"
    assert tags(tmp_path) == "v1.2.3" and git(tmp_path / "github", "rev-parse", "v1.2.3^{commit}") == commit(copy)
    again = make(copy, tmp_path / "bin", *RELEASE, "VERSION=1.2.3", "CONFIRM=yes")
    assert again.returncode == 2 and "released already" in again.stderr


def test_a_release_that_fails_on_the_way_has_no_tag_and_can_be_repeated(ready, tmp_path):
    copy, _, _ = ready
    registry(copy, push="exit 1")
    assert make(copy, tmp_path / "bin", *RELEASE, "VERSION=1.2.3", "CONFIRM=yes", **as_the_workflow()).returncode == 2
    assert tags(tmp_path) == ""
    # now both are there, from the first try, and nobody could push the tag
    package = copy / "build/cern-jobs-collector-1.2.3.tgz"
    package.rename(tmp_path / "pushed.tgz")
    git(copy, "-c", "user.name=somebody", "tag", "--annotate", "--message", "x", "v1.2.3")
    fake = docker(tmp_path, commit(copy), there=commit(copy))
    helm = registry(copy, pull=f'cp {tmp_path}/pushed.tgz "${{@: -1}}/{package.name}"', push="exit 1")
    result = make(copy, tmp_path / "bin", *RELEASE, "VERSION=1.2.3", "CONFIRM=yes", **as_the_workflow())
    assert result.returncode == 0, result.stderr
    assert result.stdout.count("nothing to do") == 3 and [c.split()[0] for c in changes(fake.calls)] == ["build", "build"]
    assert not [c for c in helm.calls if c.startswith("push")] and tags(tmp_path) == "v1.2.3"


def test_release_refuses(ready, tmp_path):
    copy, fake, helm = ready

    def refused(version, says):
        result = make(copy, tmp_path / "bin", *RELEASE, f"VERSION={version}", "CONFIRM=yes")
        assert result.returncode == 2 and says in result.stderr, result.stderr

    refused("", "VERSION= has to be a version")
    refused("v1.2.3", "VERSION= has to be a version")
    refused("1.2.4", "Chart.yaml does not say 'version: 1.2.4'")
    (copy / "new").touch()
    refused("1.2.3", "changes that are in no commit")
    committed(copy)
    refused("1.2.3", "is not on main on GitHub")
    git(copy, "remote", "set-url", "origin", str(tmp_path / "nowhere"))
    refused("1.2.3", "nowhere")
    assert (fake.calls, helm.calls) == ([], [])


CHART_PUSH = ("chart-push", "REGISTRY=registry.example/we")


def test_chart_push_wants_a_package_of_what_is_committed(ready, tmp_path):
    copy, _, helm = ready
    assert "make chart-package" in make(copy, tmp_path / "bin", *CHART_PUSH, "CONFIRM=yes").stderr
    make(copy, tmp_path / "bin", "chart-package")
    result = make(copy, tmp_path / "bin", *CHART_PUSH)
    assert result.returncode == 2 and "oci://registry.example/we/charts" in result.stdout and "CONFIRM=yes" in result.stderr
    (copy / "charts/cern-jobs-collector/values.yaml").write_text("changed: true")
    assert "in no commit" in make(copy, tmp_path / "bin", *CHART_PUSH, "CONFIRM=yes").stderr
    assert not [c for c in helm.calls if c.startswith("push")]


def test_chart_push_never_overwrites_a_version(ready, tmp_path):
    """Whoever depends on it has its number in a Chart.lock, and that does not hold the content."""
    copy, _, _ = ready
    make(copy, tmp_path / "bin", "chart-package")
    package = copy / "build/cern-jobs-collector-1.2.3.tgz"
    shutil.copy(package, tmp_path / "pushed.tgz")
    helm = registry(copy, pull=f'cp {tmp_path}/pushed.tgz "${{@: -1}}/{package.name}"')
    result = make(copy, tmp_path / "bin", *CHART_PUSH, "CONFIRM=yes")
    assert result.returncode == 0 and "nothing to do" in result.stdout, result.stderr
    with (copy / "charts/cern-jobs-collector/values.yaml").open("a") as values:
        values.write("# one word more\n")
    committed(copy)
    make(copy, tmp_path / "bin", "chart-package")
    result = make(copy, tmp_path / "bin", *CHART_PUSH, "CONFIRM=yes")
    assert result.returncode == 2 and "one word more" in result.stdout and "take another version" in result.stderr
    assert not [c for c in helm.calls if c.startswith("push")]


def test_chart_push_does_not_take_a_registry_that_is_away_for_an_empty_one(ready, tmp_path):
    copy, _, _ = ready
    helm = registry(copy, pull="echo 'Bad Gateway' >&2; exit 1")
    make(copy, tmp_path / "bin", "chart-package")
    result = make(copy, tmp_path / "bin", *CHART_PUSH, "CONFIRM=yes")
    assert result.returncode == 2 and "Bad Gateway" in result.stderr
    assert not [c for c in helm.calls if c.startswith("push")]


def test_chart_public_asks_without_a_login(ready, tmp_path):
    copy, _, _ = ready
    where = 'echo "$HELM_REGISTRY_CONFIG $DOCKER_CONFIG"'
    helm = StandIn(copy / "build/bin", "helm", {"*' --version 1.2.3'": where, "*": "exit 1"})
    login = {"DOCKER_CONFIG": "/with/a/login", "HELM_REGISTRY_CONFIG": "/with/a/login"}
    result = make(copy, tmp_path / "bin", "chart-public", "REGISTRY=registry.example/we", "VERSION=1.2.3", **login)
    assert result.returncode == 0 and "/with/a/login" not in result.stdout, result.stderr
    assert helm.calls == ["show chart oci://registry.example/we/charts/cern-jobs-collector --version 1.2.3"]
    assert make(copy, tmp_path / "bin", "chart-public", "VERSION=9").returncode == 2


def test_secrets_finds_a_token_wherever_it_is_in_the_history(copy, tmp_path):
    (copy / "build/bin").mkdir(parents=True)
    (copy / "build/bin/gitleaks").symlink_to(REPO / "build/bin/gitleaks")
    assert make(copy, tmp_path, "secrets").returncode == 0
    token = "ghp_" + "".join(random.choices(string.ascii_letters + string.digits, k=36))  # made here, or it would be found in this file
    (copy / "notes").write_text(f"token = {token}\n")
    git(copy, "add", "notes")
    result = make(copy, tmp_path, "secrets")
    assert result.returncode == 2 and token not in result.stdout + result.stderr, "before it is committed, and without repeating it"
    committed(copy)
    (copy / "notes").unlink()
    committed(copy)
    assert make(copy, tmp_path, "secrets").returncode == 2, "deleted is not gone"


def test_secrets_does_not_trust_half_a_history(copy, tmp_path):
    (copy / "new").touch()
    committed(copy)
    git(tmp_path, "clone", "--quiet", "--depth", "1", f"file://{copy}", "shallow")
    gitleaks = StandIn(tmp_path / "shallow/build/bin", "gitleaks")
    result = make(tmp_path / "shallow", tmp_path, "secrets")
    assert result.returncode == 2 and "only a part of the history" in result.stderr
    assert gitleaks.calls == []


def chart_lint(there, tmp_path, kubeconform: str):
    """scripts/chart-lint.sh with a ct and a helm that say yes, and this for kubeconform."""
    tools = tmp_path / "bin"
    StandIn(tools, "ct")
    StandIn(tools, "helm", {"'template '*": "echo 'kind: ConfigMap'"})
    StandIn(tools, "sleep")
    calls = StandIn(tools, "kubeconform", {"*": kubeconform})
    env = {"PATH": f"{tools}:{os.environ['PATH']}", "HOME": str(tmp_path), "TMPDIR": str(tmp_path)}
    result = subprocess.run([there / "scripts/chart-lint.sh", "charts/cern-jobs-collector"], cwd=there, env=env, capture_output=True, text=True, timeout=60)
    return result, calls.calls


CHECKS = 2 * len(list((REPO / "charts/cern-jobs-collector/ci").glob("*-values.yaml")))  # two versions of Kubernetes for each
NOT_FETCHED = "stdin - Deployment x failed validation: failed downloading schema at https://example.org/x.json: giving up after 3 attempt(s)"


def test_a_schema_that_could_not_be_fetched_is_tried_again(copy, tmp_path):
    """GitHub's runners do not always reach them. The first check fails twice, then all pass."""
    fails_twice = f'if [ "$(grep -c . "{tmp_path}/bin/kubeconform.log")" -le 2 ]; then echo "{NOT_FETCHED}"; exit 1; fi'
    result, calls = chart_lint(copy, tmp_path, fails_twice)
    assert result.returncode == 0 and len(calls) == CHECKS + 2, result.stdout + result.stderr
    assert result.stdout.count("again in 5 s") == 2
    assert all(f"-cache {copy}/build/bin/../schemas " in call for call in calls), calls[0]


@pytest.mark.parametrize("says, tries", [(NOT_FETCHED, 5), ("stdin - Deployment x is invalid: problem validating schema", 1)], ids=["never fetched", "invalid"])
def test_what_stays_wrong_fails(copy, tmp_path, says, tries):
    """A download is tried five times, and what Kubernetes would not take once."""
    result, calls = chart_lint(copy, tmp_path, f'echo "{says}"; exit 1')
    assert result.returncode != 0 and len(calls) == tries and says in result.stdout, result.stdout + result.stderr


def test_each_kind_has_one_place_for_its_schema(copy, tmp_path):
    """kubeconform keeps no 404: a first place without a schema would be asked in every run, whatever has been kept."""
    result, calls = chart_lint(copy, tmp_path, "true")
    assert result.returncode == 0, result.stdout + result.stderr
    assert [call.split().count("-schema-location") for call in calls] == [1] * CHECKS
