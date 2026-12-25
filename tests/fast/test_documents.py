"""The documents name things that exist: targets, their settings, files, sections of the runbooks."""

from __future__ import annotations

import re

import pytest
from stand_in import REPO

DOCUMENTS = [REPO / "README.md", *(REPO / "docs").rglob("*.md"), *(REPO / "charts").rglob("*.md")]
MAKEFILE = (REPO / "Makefile").read_text()
TARGETS = set(re.findall(r"^\.PHONY: (\S+)$", MAKEFILE, re.MULTILINE))
SETTINGS = set(re.findall(r"^([A-Z_]+) (?:\?|:)?= ?", MAKEFILE, re.MULTILINE)) | {"KUBECONFIG"}
CODE = re.compile(r"```bash\n(.*?)```|`(make [^`]+)`", re.DOTALL)


@pytest.mark.parametrize("document", DOCUMENTS, ids=lambda path: str(path.relative_to(REPO)))
def test_documents(document):
    text = document.read_text()
    for link in re.findall(r"\]\((?!https?://|#)([^)#]+)", text):
        assert (document.parent / link).exists(), link
    for block, inline in CODE.findall(text):
        code = (block or inline).replace("\\\n", " ")
        for command in re.findall(r"(?:^|&& )\s*make ([^#\n&]*)", code, re.MULTILINE):
            for word in command.split():
                name = word.split("=")[0]
                assert name in (SETTINGS if "=" in word else TARGETS), f"make {command}: {word}"


def test_the_alerts_and_the_source_point_to_sections_that_are_about_it():
    """They name sections by their number."""
    for runbook, sections in {"mlclient.md": {3: "Secrets", 4: "certificate", 6: "working"}, "job-details-fetcher.md": {2: "limits", 5: "working"}}.items():
        titles = dict(re.findall(r"^## (\d)\. (.*)$", (REPO / "docs/operations" / runbook).read_text(), re.MULTILINE))
        for number, word in sections.items():
            assert word in titles[str(number)], (runbook, number)


def test_every_target_of_operation_is_in_a_runbook():
    operation = MAKEFILE[MAKEFILE.index("##@ Operation, only looking") : MAKEFILE.index("# Tools and packages")]
    runbooks = "".join(path.read_text() for path in (REPO / "docs/operations").glob("*.md"))
    assert {t for t in re.findall(r"^\.PHONY: (\S+)$", operation, re.MULTILINE) if f"make {t}" not in runbooks} == set()
