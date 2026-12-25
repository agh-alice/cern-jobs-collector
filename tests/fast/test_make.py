"""The Makefile and the scripts behind it."""

from __future__ import annotations

import re
import shutil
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
    """The Makefile and its scripts in a repository of their own, with one commit that is on GitHub."""
    there = tmp_path / "repository"
    there.mkdir()
    shutil.copy(REPO / "Makefile", there)
    shutil.copytree(REPO / "scripts", there / "scripts")
    git = ["git", "-c", "user.name=test", "-c", "user.email=test@example.org", "-c", "commit.gpgsign=false"]
    for command in (["init", "--quiet"], ["add", "."], ["commit", "--quiet", "-m", "one"], ["update-ref", "refs/remotes/origin/main", "HEAD"]):
        subprocess.run([*git, *command], cwd=there, check=True)
    return there


def commit(repository) -> str:
    return subprocess.run(["git", "rev-parse", "HEAD"], cwd=repository, check=True, capture_output=True, text=True).stdout.strip()


def docker(tmp_path, revision) -> StandIn:
    return StandIn(tmp_path / "bin", "docker", {
        "'image inspect --format {{index '*": f"echo '{revision}'",
        "'image inspect --format {{range '*": "echo other.example/x@sha256:1; echo registry.example/collector@sha256:2",
    })  # fmt: skip


def changes(calls: list[str]) -> list[str]:
    return [c for c in calls if not c.startswith("image inspect")]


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
    assert changes(fake.calls) == ["tag mine:1 registry.example/collector:1.2.3", "push registry.example/collector:1.2.3"]
    assert result.stdout.splitlines()[-1] == "registry.example/collector@sha256:2"


def test_push_refuses_what_is_in_no_commit_on_github(copy, tmp_path):
    ours = commit(copy)
    for revision, says in ((f"{ours}-changed", "not made of a commit"), ("", "not made of a commit"), ("0" * 40, "on no branch")):
        fake = docker(tmp_path, revision)
        result = make(copy, tmp_path / "bin", *PUSH, "CONFIRM=yes")
        assert result.returncode == 2 and says in result.stderr, (revision, result.stderr)
        assert changes(fake.calls) == []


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
    clean, changed = (re.search(r"image\.revision=(\S+)", call)[1] for call in fake.calls)
    assert (clean, changed) == (commit(copy), commit(copy) + "-changed")


def test_no_target_hides_a_failure(copy, tmp_path):
    StandIn(tmp_path / "bin", "docker", {"*": "exit 1"})
    assert make(copy, tmp_path / "bin", "build").returncode == 2
    assert make(copy, tmp_path / "bin", *PUSH, "CONFIRM=yes").returncode == 2
