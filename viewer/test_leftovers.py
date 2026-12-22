"""What the viewer leaves in its runtime folder after a trace it could not read, or once it is stopped: nothing.

Runs the built jar (build.sh) on synthetic traces, no phones or network. Java 17+ from JAVA_HOME or the PATH:
    python3 -I test_leftovers.py
"""

import gzip
import json
import os
import shutil
import signal
import socket
import struct
import subprocess
import tempfile
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path

BUILD = Path(__file__).resolve().parent / "build"
JAVA = str(Path(os.environ["JAVA_HOME"], "bin", "java")) if os.environ.get("JAVA_HOME") else "java"
WINDOWS = os.name == "nt"
START = 1_700_000_000_000
PLACES = [[START + i * 1000, 50 + i / 10_000, 14 + i / 10_000] for i in range(5)]


def frame(second):
    """A Samsung modem's DM frame: the serving LTE cell."""
    b = bytearray(45)
    b[0], b[-1] = 0x7F, 0x7E
    struct.pack_into("<H", b, 1, len(b) - 2)
    struct.pack_into("<H", b, 4, len(b) - 5)
    b[8:11] = b"\xa1\x22\x02"
    struct.pack_into("<I", b, 11, 32768 * second)
    for at, value in (15, 101), (23, 1500), (35, 9000), (39, 1000):
        struct.pack_into("<I", b, at, value)
    struct.pack_into("<H", b, 27, 51)
    struct.pack_into("<h", b, 31, -9000)
    return bytes(b)


FRAMES = [b"\xee" + struct.pack("<Q", START)] + [frame(i) for i in range(6)]
JUNK = [bytes((i * 37 + n * 11) & 0xFF for i in range(200)) for n in range(300)]


class Viewer:
    """The service on its own port, store and runtime folder."""

    def __init__(self, root, **settings):
        self.run = root / "run"
        with socket.socket() as free:
            free.bind(("127.0.0.1", 0))
            self.port = free.getsockname()[1]
        env = {**os.environ, "EFIRA_MLOG_RUN": str(self.run), "EFIRA_MLOG_STORE": str(root / "store"),
               "EFIRA_MLOG_PORT": str(self.port), **settings}
        self.process = subprocess.Popen([JAVA, "-Xmx512m", "-jar", str(BUILD / "efira-mlog.jar")], env=env,
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(300):
            try:
                socket.create_connection(("127.0.0.1", self.port), 1).close()
                return
            except OSError:
                time.sleep(0.1)
        raise AssertionError("the viewer did not start")

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.process.kill()
        self.process.wait()

    def send(self, meta, records):
        """A trace as the page sends it; the answer's status and why it was refused."""
        head = json.dumps(meta).encode()
        body = b"EFIRADG1" + struct.pack("<I", len(head)) + head + b"".join(struct.pack("<I", len(r)) + r for r in records)
        request = urllib.request.Request(f"http://127.0.0.1:{self.port}/api/mlog/iphone", gzip.compress(body), {
            "Content-Type": "application/octet-stream", "X-Efira-Mlog": "1", "X-Efira-Name": "test"})
        try:
            with urllib.request.urlopen(request, timeout=60) as answer:
                return answer.status, None
        except urllib.error.HTTPError as refused:
            return refused.code, json.loads(refused.read())["error"]

    def left(self):
        return sorted(str(p.relative_to(self.run)) for p in self.run.rglob("*"))


class Leftovers(unittest.TestCase):
    def setUp(self):
        folder = tempfile.mkdtemp(prefix="efira-leftovers-")
        self.addCleanup(shutil.rmtree, folder, True)
        self.root = Path(folder)

    def test_unreadable(self):
        with Viewer(self.root) as viewer:
            for meta in ({"kind": "log"}, {"kind": "trp", "modem": "shannon"}, {"kind": "trp", "modem": "values"}, {"kind": "trp"}, {}):
                with self.subTest(meta=meta):
                    status, why = viewer.send({**meta, "places": PLACES}, JUNK)
                    self.assertEqual(status, 422, why)
                    self.assertEqual(viewer.left(), [])

    @unittest.skipIf(WINDOWS, "the reader here is a shell script")
    def test_past_the_time(self):
        """A reader that does not end is ended with the JVM that waits for it."""
        reader = self.root / "efira-sdmread"
        reader.write_text('#!/bin/sh\necho $$ > "$0.pid"\nexec sleep 50\n')
        reader.chmod(0o755)
        with Viewer(self.root, EFIRA_MLOG_QDSS=str(self.root / "efira-qdss"), EFIRA_MLOG_TRACE_SECONDS="3") as viewer:
            status, why = viewer.send({"kind": "trp", "modem": "shannon", "places": PLACES}, FRAMES)
            self.assertEqual((status, why), (422, "the trace took too long to read"))
            self.assertEqual(viewer.left(), [])
            with self.assertRaises(ProcessLookupError):
                os.kill(int((self.root / "efira-sdmread.pid").read_text()), 0)

    def test_left_by_a_killed_service(self):
        run = self.root / "run"
        for name in ("a.mlog", "iphone-1/log-2/track.gpx", "iphone-3.ediag", "log-4/modem.log", "trp-5/track.gpx",
                     "efira-raw6/lines", "log-notes/keep", "keep.txt"):
            (run / name).parent.mkdir(parents=True, exist_ok=True)
            (run / name).write_text("x")
        with Viewer(self.root) as viewer:
            self.assertEqual(viewer.left(), ["keep.txt", "log-notes", "log-notes/keep"])

    @unittest.skipIf(WINDOWS, "a process there is not asked to stop")
    @unittest.skipUnless((BUILD / "efira-sdmread").exists(), "no efira-sdmread: build.sh found no C compiler")
    def test_stopped_with_a_log_open(self):
        with Viewer(self.root) as viewer:
            status, why = viewer.send({"kind": "trp", "modem": "shannon", "places": PLACES}, FRAMES)
            self.assertEqual(status, 200, why)
            self.assertEqual([Path(name).suffix for name in viewer.left()], [".mlog"])
            viewer.process.send_signal(signal.SIGTERM)
            viewer.process.wait(20)
            self.assertEqual(viewer.left(), [])


if __name__ == "__main__":
    unittest.main()
