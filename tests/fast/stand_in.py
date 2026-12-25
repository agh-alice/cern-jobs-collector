"""A program under a real one's name that does nothing but write down how it was called, and give the answers it is told to.
Nothing that the tests of our scripts start may reach a registry, a cluster or CERN."""

from __future__ import annotations

import os
import subprocess
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]


class StandIn:
    def __init__(self, directory: Path, name: str, answers: dict[str, str] | None = None):
        """`answers`: a pattern of the shell for the arguments, and the commands that answer it."""
        directory.mkdir(parents=True, exist_ok=True)
        self.log = directory / f"{name}.log"
        self.log.write_text("")
        cases = "".join(f"  {pattern}) {answer} ;;\n" for pattern, answer in (answers or {}).items())
        program = directory / name
        program.write_text(f'#!/bin/bash\nprintf "%s\\n" "$*" >> "{self.log}"\ncase "$*" in\n{cases}esac\n')
        program.chmod(0o755)

    @property
    def calls(self) -> list[str]:
        return self.log.read_text().splitlines()


def make(directory: Path, stand_ins: Path, *arguments: str, **environment: str) -> subprocess.CompletedProcess:
    """`make`, with nothing of our own environment: whoever runs the tests may have a KUBECONFIG or a token in theirs."""
    env = {"PATH": f"{stand_ins}:{os.environ['PATH']}", "HOME": str(stand_ins), "TMPDIR": str(stand_ins), **environment}
    return subprocess.run(["make", "--no-print-directory", *arguments], cwd=directory, env=env, capture_output=True, text=True, timeout=60)
