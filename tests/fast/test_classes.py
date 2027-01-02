"""Where the classes of MonALISA's answers come from (docs/decisions/0015)."""

from __future__ import annotations

import re
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]


def test_every_file_that_the_image_takes_from_an_address_has_its_checksum():
    dockerfile = (REPO / "Dockerfile").read_text()
    added = re.findall(r"^ADD (.*?)(?<!\\)\n", dockerfile, re.MULTILINE | re.DOTALL)
    assert len(added) == 17 and all(re.match(r"--checksum=sha256:[0-9a-f]{64} ", one) for one in added)
    collectors = dockerfile.split(" AS collector\n")[1].split("\nFROM ")[0]
    assert "COPY --from=build /jini jini/" in collectors


def test_the_program_itself_sees_to_it_that_none_is_fetched():
    """Not the command line, where somebody could leave it out."""
    source = (REPO / "src/MonalisaSource.java").read_text()
    assert source.count('System.setProperty("java.rmi.server.RMIClassLoaderSpi", LocalClasses.class.getName());') == 1


def test_they_are_last_on_the_collectors_class_path_wherever_it_is_started():
    for file in ("charts/cern-jobs-collector/templates/collector.yaml", "tests/collector_image_starts.sh"):
        assert 'lib/*.jar):otel/*:jini/*"' in (REPO / file).read_text(), file
