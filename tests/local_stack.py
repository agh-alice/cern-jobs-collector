"""A real PostgreSQL 18 from the `pixeltable-pgserver` wheel (no wheel has 19 yet), started on a free port. No Docker, no
root. Another one: `POSTGRES_BIN=/usr/lib/postgresql/19/bin tests/run.sh ...`

From datalake-v2, ingest/tests/local_stack.py, without what only its pipeline needs.
"""

from __future__ import annotations

import contextlib
import importlib.util
import os
import socket
import subprocess
import uuid
from pathlib import Path

import psycopg2

SCHEMA_SQL = Path(__file__).parent / "collector_schema.sql"


def _postgres_bin() -> Path:
    if given := os.environ.get("POSTGRES_BIN"):
        return Path(given)
    # Only its programs are wanted, so it is not imported: that sets up directories
    # for a server of its own. `pginstall` beside this one is PostgreSQL 16.
    (package,) = importlib.util.find_spec("pixeltable_pgserver").submodule_search_locations
    return Path(package) / "pginstall18" / "bin"


class PostgresServer:
    def __init__(self, root: Path):
        self.root = Path(root)
        self.bin = _postgres_bin()
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            self.port = probe.getsockname()[1]

    def start(self) -> None:
        self.data = self.root / "data-1"
        self._run("initdb", "-D", self.data, "-U", "postgres", "-A", "trust", "--no-sync")
        self._serve()
        with contextlib.closing(self.connect("postgres", "postgres")) as admin:
            # NOT a superuser: production's mon_user is an ordinary owner role,
            # so whatever runs here must work without privileges.
            admin.cursor().execute("CREATE ROLE mon_user LOGIN")

    def _run(self, program: str, *args) -> None:
        subprocess.run([self.bin / program, *args], check=True, stdout=subprocess.DEVNULL)

    def _serve(self) -> None:
        options = f"-p {self.port} -c listen_addresses=127.0.0.1 -c unix_socket_directories= -c fsync=off -c synchronous_commit=off -c full_page_writes=off"
        self._run("pg_ctl", "-D", self.data, "-w", "-l", self.root / "log", "-o", options, "start")

    def stop(self) -> None:
        self._run("pg_ctl", "-D", self.data, "-m", "immediate", "stop")

    def copy_to_replica(self) -> None:
        """What an asynchronous replica has at this moment."""
        self.replica = self.data.with_name(f"data-{int(self.data.name.split('-')[1]) + 1}")
        self._run(
            "pg_basebackup", "-D", self.replica, "-h", "127.0.0.1", "-p", str(self.port), "-U", "postgres",
            "-X", "stream", "-c", "fast", "--no-sync",
        )  # fmt: skip

    def fail_over(self) -> None:
        """The primary dies and the replica is promoted: a real promotion, so
        the system identifier stays, the timeline changes, everything written
        since `copy_to_replica` is gone, and its transaction ids are used again.
        Open connections are dead afterwards."""
        self.stop()
        self.data = self.replica
        (self.data / "standby.signal").touch()
        self._serve()
        self._run("pg_ctl", "-D", self.data, "-w", "promote")

    def connect(self, dbname: str, user: str = "mon_user"):
        conn = psycopg2.connect(host="127.0.0.1", port=self.port, dbname=dbname, user=user)
        conn.autocommit = True
        return conn

    @contextlib.contextmanager
    def database(self, tables: bool = True):
        name = f"landing_{uuid.uuid4().hex[:12]}"
        with contextlib.closing(self.connect("postgres", "postgres")) as admin:
            admin.cursor().execute(f"CREATE DATABASE {name} OWNER mon_user")
        db = LandingDatabase(self, name)
        try:
            if tables:
                db.execute(SCHEMA_SQL.read_text())
            yield db
        finally:
            db.close()
            with contextlib.closing(self.connect("postgres", "postgres")) as admin:
                admin.cursor().execute(f"DROP DATABASE {name} WITH (FORCE)")


class LandingDatabase:
    def __init__(self, server: PostgresServer, name: str):
        self.server = server
        self.name = name
        self._conn = None

    @property
    def conn(self):
        if self._conn is None:
            self._conn = self.server.connect(self.name)
        return self._conn

    def connect(self):
        return self.server.connect(self.name)

    def execute(self, sql: str, params=None) -> None:
        with self.conn.cursor() as cur:
            cur.execute(sql, params)

    def rows(self, sql: str, params=None) -> list[tuple]:
        with self.conn.cursor() as cur:
            cur.execute(sql, params)
            return cur.fetchall()

    def close(self) -> None:
        if self._conn is not None:
            self._conn.close()
            self._conn = None
