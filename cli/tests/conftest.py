import fcntl
import os
import pty
import select
import signal
import struct
import subprocess
import termios
import time
from pathlib import Path

import pyte
import pytest

ROOT = Path(__file__).parents[2]
BINARY = Path(os.environ.get("YOND") or ROOT / "cli/build/bin/linuxX64/debugExecutable/yond.kexe")
BIN = ROOT / "backend/.venv/bin"


class Setup:
    """A daemon with the fake agent, and the environment for its clients."""

    def __init__(self, path: Path):
        self.home, self.config, self.project = path / "yondd", path / "config", path / "project"
        self.project.mkdir()
        self.env = os.environ | {"YOND_HOME": str(self.home), "XDG_CONFIG_HOME": str(self.config), "FAKE_AGENT_STATE": str(path / "agent.json")}

    def start(self):
        agent = f"{BIN}/python {ROOT}/backend/tests/fake_agent.py"
        self.process = subprocess.Popen([BIN / "yondd", "run", "--host", "127.0.0.1", "--port", "0", "--no-sandbox", "--agent", agent], env=self.env)
        deadline = time.monotonic() + 10
        while subprocess.run([BINARY, "status"], env=self.env, capture_output=True, text=True).stdout.find("ready") < 0:
            assert time.monotonic() < deadline and self.process.poll() is None
            time.sleep(0.05)

    def stop(self, how=signal.SIGTERM):
        self.process.send_signal(how)
        self.process.wait(10)

    def yondd(self, *args):
        return subprocess.run([BIN / "yondd", *args], env=self.env, capture_output=True, text=True, check=True, timeout=10).stdout

    def link(self):
        return next(line for line in self.yondd("pair", "--address", "127.0.0.1").splitlines() if line.startswith("yond://"))

    def yond(self, *args, code=0, **env):
        done = subprocess.run([BINARY, *args], env=self.env | env, cwd=self.project, capture_output=True, text=True, timeout=20)
        assert done.returncode == code, done
        assert (done.stderr == "") == (code == 0), done
        return done.stdout + done.stderr


@pytest.fixture(scope="session")
def daemon(tmp_path_factory):
    setup = Setup(tmp_path_factory.mktemp("yond"))
    setup.start()
    yield setup
    setup.stop()
    assert setup.process.returncode == 0


@pytest.fixture
def setup(daemon, tmp_path):
    """Each test with its own client configuration and project folder."""
    daemon.config, daemon.project = tmp_path / "config", tmp_path / "project"
    daemon.config.mkdir()
    daemon.project.mkdir()
    daemon.env["XDG_CONFIG_HOME"] = str(daemon.config)
    return daemon


class Term:
    """yond in a terminal of its own."""

    def __init__(self, setup, *args, width=70, height=24):
        self.screen = pyte.HistoryScreen(width, height, history=5000, ratio=1)
        self.stream = pyte.ByteStream(self.screen)
        self.pid, self.fd = pty.fork()
        if self.pid == 0:
            os.chdir(setup.project)
            time.sleep(0.05)  # for the size
            os.execve(BINARY, [str(BINARY), *args], setup.env)
        self.resize(width, height)
        self.code = None

    def resize(self, width, height):
        fcntl.ioctl(self.fd, termios.TIOCSWINSZ, struct.pack("4H", height, width, 0, 0))
        self.screen.resize(height, width)

    def pump(self, seconds):
        if self.code is None and select.select([self.fd], [], [], seconds)[0]:
            try:
                self.stream.feed(os.read(self.fd, 65536))
            except OSError:
                self.code = os.waitstatus_to_exitcode(os.waitpid(self.pid, 0)[1])

    @property
    def text(self):
        """All there is, with what has scrolled away."""
        above = ["".join(line[x].data for x in range(self.screen.columns)) for line in self.screen.history.top]
        return "\n".join(line.rstrip() for line in [*above, *self.screen.display]).rstrip()

    def until(self, condition, timeout=10):
        """Waits for a text to show, or for something to be true of the whole text."""
        met = (lambda: condition in self.text) if isinstance(condition, str) else (lambda: condition(self.text))
        deadline = time.monotonic() + timeout
        while not met():
            assert time.monotonic() < deadline and self.code is None, f"{condition} not in (exit code {self.code}):\n{self.text}"
            self.pump(0.1)
        return self.text

    def type(self, text):
        os.write(self.fd, text.encode())

    def leave(self):
        self.type("\x04")
        deadline = time.monotonic() + 5
        while self.code is None:
            assert time.monotonic() < deadline, self.text
            self.pump(0.1)
        assert self.code == 0
        return self.text

    def kill(self):
        if self.code is None:
            os.kill(self.pid, signal.SIGKILL)
            os.waitpid(self.pid, 0)
        os.close(self.fd)


@pytest.fixture
def term():
    terms = []

    def open(setup, *args, **options):
        terms.append(Term(setup, *args, **options))
        return terms[-1]

    yield open
    for each in terms:
        each.kill()
