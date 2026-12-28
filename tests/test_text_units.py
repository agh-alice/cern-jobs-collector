"""The text of a trace as trace_text keeps it: what tests/java/TextUnits.java says about its classes, and the mask cut at every
place."""

from __future__ import annotations

import re
import subprocess

import pytest
import rig

NAMES = re.findall(r"static void (\w+)\(Path dir\)", (rig.HERE / "java/TextUnits.java").read_text())


@pytest.mark.parametrize("name", NAMES)
def test_text_unit(image, tmp_path, name):
    heap = ["-Xmx512m"] if "SixtyFourMebibytes" in name else []  # a quarter of the fetcher's, which holds several texts
    process = image.java("TextUnits", name, tmp_path, options=[*heap, f"-Dpairs={rig.HERE / 'trace_text_pairs.json'}"])
    assert process.wait(600) == 0


def test_the_mask_leaves_nothing_of_an_envelope_cut_at_every_place(image):
    """A made-up pair of CERN's envelopes, begun and cut off at every place, both at once too, written in seven ways: some
    109,000 cases."""
    process = image.java("Cut", stdout=subprocess.PIPE, text=True)
    said = process.communicate(timeout=300)[0]
    assert process.returncode == 0 and "nothing left anywhere" in said, said
    assert len(re.findall(r"^0 of \d+ left", said, re.MULTILINE)) == 7, said
