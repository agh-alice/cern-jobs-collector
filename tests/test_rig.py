"""What waiting for a program's page means: not yet while it lives, and a failure at once when it has ended."""

from __future__ import annotations

import http.server
import subprocess
import threading
import time

import pytest
import rig


def test_waiting_for_a_page_takes_a_refused_connection_as_not_yet():
    port = rig.free_port()
    server = None

    class Page(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"there")

        def log_message(self, *args):
            pass

    def serve():
        nonlocal server
        server = http.server.HTTPServer(("127.0.0.1", port), Page)
        server.serve_forever()

    program = subprocess.Popen(["sleep", "60"])  # it lives, and serves only after a while
    later = threading.Timer(1, serve)
    later.daemon = True
    later.start()
    try:
        assert rig.wait_for(lambda: rig.page(program, port, "metrics"), 10) == "there"
    finally:
        program.kill()
        program.wait()
        server.shutdown()


def test_waiting_for_a_page_of_a_program_that_has_ended_fails_at_once_and_says_so():
    program = subprocess.Popen(["false"])
    program.wait()
    began = time.monotonic()
    with pytest.raises(AssertionError, match="the program has ended with 1"):
        rig.wait_for(lambda: rig.page(program, rig.free_port(), "metrics"), 30)
    assert time.monotonic() - began < 5
