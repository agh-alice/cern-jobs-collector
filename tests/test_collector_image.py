"""The collector's own image has a Java runtime and only some jars of the inherited image (Dockerfile). Whether that is all
that the program and MonALISA's client need, without starting the client."""

from __future__ import annotations

import subprocess

import rig

# what is referred to and is nowhere, also with every jar of the inherited image and a whole JDK: optional parts
BASELINE = rig.HERE / "collector_missing_classes.txt"


def test_collector_image_has_every_class_that_the_program_and_the_client_reach(image):
    process = image.java("CollectorReaches", image.ours, *sorted((image.app / "lib").glob("*.jar")), stdout=subprocess.PIPE, text=True)
    said, _ = process.communicate(timeout=120)
    assert process.returncode == 0
    new = sorted(set(said.split()) - set(BASELINE.read_text().split()))
    assert not new, f"{len(new)} classes are missing in this image: {new[:20]}"
