"""The made-up pair that the loader in datalake-v2 has, too (tests/trace_text_pairs.json, written by tests/java/TextPairs.java),
read as the loader reads it: with Python's zlib and nothing else."""

from __future__ import annotations

import base64
import hashlib
import json
import zlib

from stand_in import REPO

LIMIT = 1 << 20


def test_the_made_up_texts_come_back_as_the_loader_reads_them():
    pair = json.loads((REPO / "tests/trace_text_pairs.json").read_text())
    words = base64.b64decode(pair["words"])
    assert [case["name"] for case in pair["cases"]] == ["ordinary", "umlauts and odd characters", "empty", "just below 1 MiB"]
    for case in pair["cases"]:
        text = case["text"] if "text" in case else case["unit"] * case["times"] + case["end"]
        unpacking = zlib.decompressobj(zdict=words)
        out = unpacking.decompress(base64.b64decode(case["packed"]), LIMIT)
        assert unpacking.eof and not unpacking.unconsumed_tail, case["name"]
        assert out == text.encode() and hashlib.md5(out).hexdigest() == case["md5"] and len(out) == case["bytes"], case["name"]
        assert "\0" not in text and len(out) <= LIMIT
    assert pair["cases"][-1]["bytes"] == LIMIT - 1
