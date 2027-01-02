"""What the tests run: the collector image's own Java and libraries, a stub of CERN's server, and a real PostgreSQL.

COLLECTOR_ROOT is a directory with the image's file system in it (run.sh). Everything is on 127.0.0.1.
"""

from __future__ import annotations

import collections
import contextlib
import os
import queue
import signal
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

from local_stack import PostgresServer

HERE = Path(__file__).resolve().parent
REPO = HERE.parent
CHART = REPO / "charts/cern-jobs-collector"
TABLES = CHART / "files/job-tables.sql"
INDEXES = CHART / "files/job-details-indexes.sql"
PASSPHRASE = "for this test only"


def out_of_reach() -> bool:
    """Whether this process has no network but its own loopback."""
    routes = Path("/proc/net/route").read_text().splitlines()[1:]
    routes6 = [r for r in Path("/proc/net/ipv6_route").read_text().splitlines() if r.split()[-1] != "lo"] if Path("/proc/net/ipv6_route").exists() else []
    return not routes and not routes6


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class Image:
    """The collector image, unpacked, with our classes compiled into it if they are not there yet."""

    def __init__(self, work: Path):
        root = Path(os.environ["COLLECTOR_ROOT"]).resolve()
        self.app = root / "app"
        # The image's Java, wherever it has it. One without a compiler gets the tests' classes compiled by another.
        self.bin = Path(os.environ.get("IMAGE_JAVA") or root / "usr/local/openjdk-11") / "bin"
        self.javac = Path(os.environ.get("IMAGE_JDK") or self.bin.parent) / "bin/javac"
        # Several jars have the same classes. In the collector's pod they come in alphabetical order.
        jars = sorted((self.app / "lib").glob("*.jar"))
        self.collector = [self.app / "bin", *jars]
        # OpenTelemetry's, for the paths, on the class path behind all of MLClient's.
        self.otel = sorted((self.app / "otel").glob("*.jar"))
        # What MonALISA's answers refer to, behind everything; only the collector's own image has it.
        self.jini = sorted((self.app / "jini").glob("*.jar"))
        self.ours = self.app / "fetcher"
        if not self.ours.is_dir():
            self.ours = self.compile(REPO / "src", work / "ours", [*self.collector, *self.otel])
        # The collector's own image has no `bin`, the inherited collector's classes, and only the jars it needs: there the
        # tests of the fetcher are not compiled, and they do not run.
        whole = (self.app / "bin").is_dir()
        ours_alone = "Collector[!s]*.java"  # not CollectorsOwn, which is the fetcher's
        self.tests = self.compile(HERE / "java", work / "tests", [self.ours, *self.collector], "*.java" if whole else ours_alone)
        self.guard = self.compile(HERE / "java/guard", work / "guard", self.collector) if whole else None

    def compile(self, sources: Path, to: Path, path: list[Path], which: str = "*.java") -> Path:
        subprocess.run([self.javac, "-Xlint:all,-processing,-path", "-Werror", "-d", to, "-cp", join(path), *sources.glob(which)], check=True)
        return to

    def java(self, main: str, *args, options=(), first=None, **popen) -> subprocess.Popen:
        path = [first or self.tests, self.ours, *self.collector, *self.otel, *self.jini]
        return subprocess.Popen([self.bin / "java", "-Dfile.encoding=UTF-8", *options, "-cp", join(path), main, *map(str, args)], cwd=self.app, **popen)


def join(path) -> str:
    return ":".join(map(str, path))


class Key:
    """A throwaway grid certificate. With this name in it, the library knows its user without asking CERN's LDAP."""

    def __init__(self, work: Path, subject: str = "/C=ch/O=AliEn/CN=Users/CN=test/OU=admin"):
        self.dir = work
        trusts = work / "trusts"
        trusts.mkdir(parents=True)
        self.cert, self.key, self.store = work / "usercert.pem", work / "userkey.pem", work / "server.p12"

        def openssl(*args):
            subprocess.run(["openssl", *args], check=True, stderr=subprocess.DEVNULL)

        openssl("req", "-x509", "-newkey", "rsa:2048", "-days", "2", "-subj", subject, "-keyout", self.key, "-out", self.cert, "-passout", f"pass:{PASSPHRASE}")
        openssl("x509", "-in", self.cert, "-outform", "der", "-out", trusts / "test.der")
        openssl("pkcs12", "-export", "-in", self.cert, "-inkey", self.key, "-passin", f"pass:{PASSPHRASE}", "-out", self.store, "-passout", "pass:stub")
        self.options = [f"-Dtrusted.certificates.location={trusts}", "-Dhostname=test.example"]
        self.env = {"X509_USER_CERT": str(self.cert), "X509_USER_KEY": str(self.key)}


class SlowRoad:
    """A way to the database on which every statement takes `seconds` longer: the collector's writes were measured at 30 to
    70 ms each. Like the database's Service, it keeps its address in a failover."""

    def __init__(self, server: PostgresServer, seconds: float):
        self.server, self.seconds = server, seconds
        self.cut = False  # from then on, whatever is sent in either direction gets lost, without an error for anybody
        self.lost: list[socket.socket] = []
        self.door = socket.create_server(("127.0.0.1", 0))
        self.port = self.door.getsockname()[1]
        threading.Thread(target=self._open, daemon=True).start()

    def _open(self):
        while True:
            client, _ = self._accept()
            if self.cut:
                self.lost.append(client)
                continue
            try:
                database = socket.create_connection(("127.0.0.1", self.server.port))
            except OSError:
                client.close()
                continue
            for s in (client, database):
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            under_way = queue.Queue()
            for target, args in ((self._receive, (client, under_way)), (self._deliver, (under_way, database)), (self._back, (database, client))):
                threading.Thread(target=target, args=args, daemon=True).start()

    def _accept(self):
        return self.door.accept()

    def _receive(self, client, under_way):
        data = b"-"
        while data:
            try:
                data = client.recv(1 << 20)
            except OSError:
                data = b""
            under_way.put((time.monotonic() + self.seconds, data))

    def _deliver(self, under_way, database):
        while True:
            due, data = under_way.get()
            time.sleep(max(0, due - time.monotonic()))
            if self.cut:
                self.lost.append(database)
                return
            try:
                if data:
                    database.sendall(data)
                    continue
            except OSError:
                pass
            hang_up(database)
            return

    def _back(self, database, client):
        try:
            while (data := database.recv(1 << 20)) and not self.cut:
                client.sendall(data)
        except OSError:
            pass
        if self.cut:
            self.lost.append(client)
        else:
            hang_up(client)


def hang_up(s: socket.socket) -> None:
    with contextlib.suppress(OSError):
        s.shutdown(socket.SHUT_RDWR)  # close() alone tells nobody while another thread is reading from it
    s.close()


Request = collections.namedtuple("Request", "at kind connection jobs")


class Stub:
    def __init__(self, image: Image, key: Key, jobs, work: Path, name="stub"):
        self.log = work / f"{name}.log"
        lines = work / f"{name}.jobs"
        lines.write_text("".join(j.line() + "\n" for j in jobs))
        self.process = image.java("StubJalien", key.store, "stub", lines, self.log, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        self.port = int(self.process.stdout.readline().split()[1])

    def tell(self, command: str) -> None:
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()

    def requests(self) -> list[Request]:
        found = []
        for line in self.log.read_text().splitlines():
            at, kind, connection, about = line.split("\t")
            if kind == "closed":
                continue
            found.append(Request(int(at) / 1000, kind, int(connection), [int(x) for x in about.split(",") if x.isdigit()]))
        return sorted(found)

    def most_connections(self, begin: float = 0) -> int:
        """How many were open at once, used or not, after `begin`."""
        most = now = 0
        for line in self.log.read_text().splitlines():
            at, kind, *_ = line.split("\t")
            before, now = now, now + {"connect": 1, "closed": -1}.get(kind, 0)
            if int(at) / 1000 >= begin:
                most = max(most, before, now)
        return max(most, now)

    def stop(self) -> None:
        self.process.kill()
        self.process.wait()


class Fetcher:
    def __init__(
        self, image: Image, key: Key, port: int, landing, work: Path, name: str, rate, connections, faster=1, options=(), road=None, first=None, mean=None, running_ask=None,
        keep_usage=None, keep_text=None, otel=None,
    ):  # fmt: skip
        self.state = work / f"{name}-state"
        self.state.mkdir(exist_ok=True)
        self.metrics_port = free_port()
        self.log = work / f"{name}.log"
        env = {
            "PATH": os.environ["PATH"], "HOME": str(self.state), "STATE_DIR": str(self.state), "JALIEN_SERVER": f"127.0.0.1:{port}",
            "MAX_REQUESTS_PER_SECOND": str(rate), "MAX_CONNECTIONS": str(connections), "METRICS_PORT": str(self.metrics_port),
            "POSTGRES_HOST": "127.0.0.1", "POSTGRES_PORT": str((road or landing.server).port), "POSTGRES_DB": landing.name,
            "POSTGRES_USER": "mon_user", "POSTGRES_PASSWORD": "unused", **key.env,
        }  # fmt: skip
        if mean is not None:
            env["MEAN_REQUESTS_PER_SECOND"] = str(mean)
        if running_ask is not None:  # as the chart gives it where MLClient is off
            env["RUNNING_ASK_SECONDS"] = str(running_ask)
        if keep_usage is not None:  # as the chart gives it, from fetcher.usage
            env["KEEP_USAGE"] = keep_usage
        if keep_text is not None:  # as the chart gives it, from fetcher.text
            env["KEEP_TEXT"] = keep_text
        env.update(otel or {})  # OTEL_... variables, as the chart gives them from fetcher.otel
        options = ["-Xmx1g", f"-Dfetcher.faster={faster}", f"-Djava.io.tmpdir={self.state}", *key.options, *options]
        with self.log.open("a") as log:
            self.process = image.java("Fetcher", options=options, first=first or image.guard, env=env, stdin=subprocess.PIPE, stdout=log, stderr=log, text=True)
        self.process.stdin.write(PASSPHRASE + "\n")
        self.process.stdin.close()

    def page(self, name: str) -> str:
        return page(self.process, self.metrics_port, name)

    def metrics(self) -> dict[str, float]:
        return {k: float(v) for k, v in (line.rsplit(" ", 1) for line in self.page("metrics").splitlines() if not line.startswith("#"))}

    def cpu_seconds(self) -> float:
        return sum(int(x) for x in Path(f"/proc/{self.process.pid}/stat").read_text().rsplit(")")[-1].split()[11:13]) / os.sysconf("SC_CLK_TCK")

    def most_memory_mb(self) -> int:
        return next(int(line.split()[1]) // 1024 for line in Path(f"/proc/{self.process.pid}/status").read_text().splitlines() if line.startswith("VmHWM"))

    def kill(self) -> None:
        self.process.send_signal(signal.SIGKILL)
        self.process.wait()

    def stop(self) -> float:
        """SIGTERM, as Java gets it where no shell is in front of it. @return the seconds until it has ended"""
        began = time.monotonic()
        self.process.send_signal(signal.SIGTERM)
        self.process.wait(60)
        return time.monotonic() - began


def run(command, environment=None) -> str:
    return subprocess.run(command, check=True, capture_output=True, text=True, env={**os.environ, **(environment or {})}).stdout


def psql(landing, file: Path) -> str:
    server = landing.server
    return run([server.bin / "psql", "-X", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-p", str(server.port), "-U", "mon_user", "-d", landing.name, "-f", file])


def rows(landing) -> dict[str, dict[int, tuple]]:
    """Everything the collector's loops write, by job; numbers as text, so that 0.5 and 0.500000 differ."""
    found = {}
    for table, columns in {
        "job_info": "jdl_set, trace_set, status, job_submit_timestamp, site",
        "mon_jdls": "LPMJobTypeID, full_jdl",
        "trace": "aliEnCpuEfficiency::text, cpuTime::text, host, maxRSS, cpuEfficiency, finalTimestamp, masterJobID, pid, requestedCPUs, requestedTTL, "
        "runningTimestamp, savingTimestamp, startedTimestamp, wallTime, maxVirt, site, lastStatusChangeTimestamp",
    }.items():
        all_rows = landing.rows(f"SELECT job_id, {columns} FROM {table}")
        found[table] = {r[0]: r[1:] for r in all_rows}
        assert len(found[table]) == len(all_rows), f"a job has two rows in {table}"
    return found


def but_for_what_we_read(ours: tuple, theirs: tuple) -> tuple:
    """The collector's row of trace, as `rows` gives it, with our masterJobID and requestedTTL. Those two differ on purpose: its
    parser never finds them in what CERN writes and leaves -1, ours reads them from the text (src/Rows.java)."""
    assert (theirs[6], theirs[9]) == (-1, -1), theirs
    return (*theirs[:6], ours[6], *theirs[7:9], ours[9], *theirs[10:])


#: the computing element of world.make's traces, and the name a test gives its site in site_names
MADE_UP = ("ALICE::Made-Up::ARC", "Made-Up-By-Name")


def name_the_made_up_element(landing) -> None:
    landing.execute("INSERT INTO site_names (trace_site, site) VALUES (%s, %s)", MADE_UP)


def but_for_the_site(ours: dict[str, dict[int, tuple]], theirs: dict[str, dict[int, tuple]], job: int, before: str | None = "Made-Up") -> tuple:
    """The collector's row of job_info, as `rows` gives it, with our site. That differs on purpose: ours is the site of the
    job's last run, by the name that site_names has for the element of its trace (src/Rows.java), NULL for one without a
    name; the test gave the collector's row its site. Where our trace names none, ours keeps what was there `before` the
    fetcher: what whoever recorded the job put into it."""
    traced = ours["trace"].get(job)
    element = traced[15] if traced else None
    site = dict([MADE_UP]).get(element) if element else before
    return (*theirs["job_info"][job][:4], site)


def collectors_own_rows(image: Image, key: Key, db: PostgresServer, jobs, work: Path) -> dict[str, dict[int, tuple]]:
    """The same jobs, given to the collector's own code, in a database of its own."""
    calm = [j for j in jobs if j.trouble != "hangup"]  # its client would try each of them six times, for 21 seconds
    stub = Stub(image, key, calm, work, "stub-for-the-collector")
    stub.tell("delay 0")
    with db.database() as landing:
        psql(landing, INDEXES)  # MLClient writes into the table as it is with our columns
        landing.execute("INSERT INTO job_info (job_id, site, last_update) SELECT unnest(%s), 'Made-Up', now() - interval '20 min'", ([j.id for j in jobs],))
        config = work / "App.properties"
        config.write_text(
            "lia.Monitor.jdbcDriverString = org.postgresql.Driver\n"
            f"lia.Monitor.ServerName = 127.0.0.1\nlia.Monitor.DatabasePort = {db.port}\nlia.Monitor.DatabaseName = {landing.name}\n"
            "lia.Monitor.UserName = mon_user\nlia.Monitor.Pass = unused\n"
        )
        options = [f"-DapiService=127.0.0.1:{stub.port}", f"-Dlia.Monitor.ConfigURL=file:{config}", "-Dalien.jobs.Trace.url=", *key.options]
        with (work / "collectors-own.log").open("w") as log:
            process = image.java("CollectorsOwn", options=options, env={**os.environ, **key.env}, stdin=subprocess.PIPE, stdout=log, stderr=log, text=True)
            process.communicate(PASSPHRASE + "\n", timeout=600)
        assert process.returncode == 0, log.name
        found = rows(landing)
    stub.stop()
    return found


def busiest(times: list[float], window: float = 1.0) -> int:
    """The most requests in any period of this many seconds."""
    most, first = 0, 0
    times = sorted(times)
    for last, t in enumerate(times):
        while t - times[first] >= window:
            first += 1
        most = max(most, last - first + 1)
    return most


class NotYet(ConnectionRefusedError):
    """A program that lives does not serve its pages yet: wait_for goes on waiting."""


def page(process: subprocess.Popen, port: int, name: str) -> str:
    """One of a program's pages. Before it serves them, NotYet; once it has ended, a failure that says so."""
    try:
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(f"http://127.0.0.1:{port}/{name}", timeout=5) as answer:
            return answer.read().decode()
    except urllib.error.URLError as e:
        if not isinstance(e.reason, ConnectionRefusedError):
            raise
        if process.poll() is not None:
            raise AssertionError(f"the program has ended with {process.returncode}: it serves no /{name}") from e
        raise NotYet(f"/{name} is not served yet") from e


def wait_for(what, seconds: float, every: float = 0.2):
    until = time.monotonic() + seconds
    while time.monotonic() < until:
        try:
            value = what()
        except NotYet:
            value = None
        if value:
            return value
        time.sleep(every)
    raise AssertionError(f"not within {seconds} s")
