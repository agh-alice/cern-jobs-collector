"""Classes come from the image and never from an address that an answer names (docs/decisions/0015)."""

from __future__ import annotations

import contextlib
import functools
import http.server
import subprocess
import threading
import zipfile

import pytest

LOCAL = "-Djava.rmi.server.RMIClassLoaderSpi=LocalClasses"


@contextlib.contextmanager
def served(directory):
    """A web server for these files, and the list of what it was asked for."""
    asked = []

    class Handler(http.server.SimpleHTTPRequestHandler):
        def log_message(self, *args):
            asked.append(self.path)

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), functools.partial(Handler, directory=directory))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        yield f"http://127.0.0.1:{server.server_address[1]}/foreign.jar", asked
    finally:
        server.shutdown()
        server.server_close()


@pytest.fixture
def foreign(image, tmp_path):
    """A jar with a class that is nowhere on the class path."""
    source = tmp_path / "Foreign.java"
    source.write_text("public class Foreign { }")
    subprocess.run([image.javac, "-d", tmp_path / "classes", source], check=True)
    (tmp_path / "web").mkdir()
    with zipfile.ZipFile(tmp_path / "web/foreign.jar", "w") as jar:
        jar.write(tmp_path / "classes/Foreign.class", "Foreign.class")
    return tmp_path / "web"


def asked_for(image, address, *options) -> list[str]:
    process = image.java("CollectorClasses", address, "Foreign", "Changes", options=options, stdout=subprocess.PIPE, text=True)
    said, _ = process.communicate(timeout=60)
    assert process.returncode == 0
    return said.splitlines()


def test_collector_classes_are_never_fetched_from_an_address(image, foreign):
    with served(foreign) as (address, asked):
        said = asked_for(image, address, LOCAL)
        assert asked == [], "nobody has been asked"
    assert [line for line in said if line.startswith(("rmi", "jini"))] == [
        "rmi Foreign not found", "jini Foreign not found", "rmi Changes here", "jini Changes here",
    ]  # fmt: skip
    assert "proxy true" in said and "annotation null" in said
    assert sum("does not have: Foreign" in line for line in said) == 1, "it says so, once"


def test_collector_classes_would_be_fetched_by_java_itself(image, foreign):
    """That the test above can see it."""
    with served(foreign) as (address, asked):
        said = asked_for(image, address)
    assert "rmi Foreign elsewhere" in said and "jini Foreign elsewhere" in said and "/foreign.jar" in " ".join(asked)


def test_collector_classes_of_the_answers_are_in_its_own_image(image):
    if (image.app / "bin").is_dir():
        pytest.skip("the large image, which the collector does not run from")
    have = {name for jar in image.jini for name in zipfile.ZipFile(jar).namelist()}
    for name in ("com/sun/jini/reggie/ConstrainableRegistrarProxy", "com/sun/jini/reggie/RegistrarProxy", "lia/Monitor/ClientsFarmProxy/ProxyService_Stub"):
        assert f"{name}.class" in have, "what the directory and the proxies answered with on 2 January 2027"
