import json
import os
import shutil
import signal
import socket
import subprocess
import sys
from pathlib import Path

import pytest

from yondd import claude
from yondd.sandbox import EXAMPLE, ConfigError, Sandbox, landlock_version, scope_sockets

pytestmark = pytest.mark.skipif(not shutil.which("bwrap"), reason="needs bubblewrap")
BACKEND = Path(__file__).parents[1]


class Home:
    """A user's home folder, with things in it that the agent should and should not see."""

    def __init__(self, path: Path):
        self.path = path / "home"
        self.data = self.path / ".local/share/yond"
        self.config = self.path / ".config/yondd/config.toml"
        self.project = self.path / "prj"
        for name, text in {
            ".ssh/id": "secret",
            ".local/share/yond/yondd.db": "secret",
            ".config/yondd/config.toml": 'root = "~/prj"\n',
            ".gemini/login": "login",
            ".gemini/config/mcp.json": "{}",
            "prj/a/file": "text",
            "tools/bin/tool": "#!/bin/sh\necho tool runs\n",
        }.items():
            (self.path / name).parent.mkdir(parents=True, exist_ok=True)
            (self.path / name).write_text(text)
        (self.path / "tools/bin/tool").chmod(0o755)

    def load(self, config: str | None = None) -> Sandbox:
        if config is not None:
            self.config.write_text(config)
        return Sandbox.load(self.config, self.data)

    def run(self, script: str, config: str | None = None) -> str:
        command = self.load(config).command(["bash", "-c", script])
        done = subprocess.run(command, preexec_fn=scope_sockets, capture_output=True, text=True, timeout=10)
        return done.stdout + done.stderr


@pytest.fixture
def home(tmp_path, monkeypatch):
    monkeypatch.setenv("HOME", str(tmp_path / "home"))
    return Home(tmp_path)


def test_what_it_sees(home):
    assert home.run("ls -A ~; cat ~/prj/a/file ~/.gemini/login; pwd").split() == [".gemini", "prj", "textlogin" + str(home.project)]
    for hidden in (home.path / ".ssh/id", home.data / "yondd.db", home.config, "/run/user", "/run/docker.sock", "/var/run/docker.sock", "/root", "/boot"):
        assert "No such file" in home.run(f"ls {hidden}"), hidden


def test_what_it_can_change(home):
    home.run("echo new > ~/prj/new; echo new > ~/.gemini/new; mkdir -p ~/.cache; echo kept > ~/.cache/x; echo x > /tmp/x; rm -rf ~/.gemini/config ~/prj/a")
    assert (home.project / "new").read_text() == "new\n" and (home.path / ".gemini/new").exists()
    assert not (home.project / "a").exists()
    assert (home.path / ".gemini/config/mcp.json").exists()  # which an agy outside would use
    assert not (home.path / ".cache").exists()
    assert home.run("cat ~/.cache/x /tmp/x") == "kept\nx\n"  # also after the agent has restarted
    home.load().clear_tmp()
    assert "No such file" in home.run("cat /tmp/x")
    for protected in ("/usr/bin/x", "/etc/hosts", "~/.gemini/config/evil"):
        assert home.run(f"echo >> {protected}").endswith(("Read-only file system\n", "Permission denied\n")), protected


def test_claudes_part(home, monkeypatch):
    """It gets the conversations from where it may work, and cannot change what the claude in terminals obeys."""
    for name, text in {
        ".local/bin/claude": "#!/bin/sh\n",
        ".claude/.credentials.json": "login",
        ".claude/history.jsonl": "private",
        ".claude/settings.json": "{}",
        ".claude/projects/-prj-a/1.jsonl": json.dumps({"type": "mode"}) + "\n" + json.dumps({"cwd": str(home.project / "a")}, separators=(",", ":")),
        ".claude/projects/-prj-secret/2.jsonl": json.dumps({"cwd": f"{home.path}/prj-secret"}, separators=(",", ":")),
        ".claude/projects/-unknown/3.jsonl": "{}",
        f".claude/projects/{str(home.project).replace('/', '-').replace('_', '-')}-empty/memory/x": "",  # nothing said there yet
        "opt/node_modules/.bin/claude-agent-acp": "#!/bin/sh\n",
    }.items():
        (home.path / name).parent.mkdir(parents=True, exist_ok=True)
        (home.path / name).write_text(text)
    (home.path / ".local/bin/claude").chmod(0o755)
    monkeypatch.setenv("PATH", f"{home.path}/.local/bin:/usr/bin:/bin")
    sandbox = home.load('root = "~/prj"\nclaude = "~/opt"')

    def run(script, *given):
        done = subprocess.run(sandbox.command(["bash", "-c", script], *given), capture_output=True, text=True, timeout=10)
        return done.stdout + done.stderr

    mine = claude.home()
    assert run("ls -A ~/.claude", mine).split() == ["projects", "settings.json"]
    found = run("cd ~/.claude/projects; find . -type f -o -name memory", mine).split()
    assert sorted(name.rsplit("/", 1)[1] for name in found) == ["1.jsonl", "memory", "x"]
    assert "No such file" in run("ls ~/.gemini", mine) and "No such file" in run("ls ~/.claude ~/opt")
    run("echo x > ~/.claude/.credentials.json; echo x > ~/.claude/CLAUDE.md; echo new > ~/.claude/projects/new; echo x > /tmp/x", mine)
    assert (home.path / ".claude/.credentials.json").read_text() == "login" and not (home.path / ".claude/CLAUDE.md").exists()
    assert (home.path / ".claude/projects/new").exists() and run("cat ~/.claude/.credentials.json", mine) == "x\n"
    assert "Read-only" in run("echo x > ~/.claude/settings.json", mine) and "No such file" in run("cat /tmp/x")
    assert run("echo $CLAUDE_CODE_EXECUTABLE; $CLAUDE_CODE_EXECUTABLE", mine) == f"{home.path}/.local/bin/claude\n"
    with pytest.raises(ConfigError, match="no claude-agent-acp"):
        home.load('root = "~/prj"\nclaude = "~/prj"')


def test_folders(home):
    for name in ("B", ".git", "c"):
        (home.project / name).mkdir()
    (home.project / "out").symlink_to(home.path)
    (home.project / "file").write_text("")
    assert home.load().folders() == [str(home.project), *(f"{home.project}/{name}" for name in ("a", "B", "c"))]


def test_read_only_tools(home):
    config = 'root = "~/prj"\nread_only = ["~/tools"]'
    assert home.run("tool", config) == "tool runs\n"
    assert "Read-only" in home.run("echo >> ~/tools/bin/tool", config)


def test_links(home):
    (home.path / "elsewhere/p").mkdir(parents=True)
    (home.project / "out").symlink_to(home.path / ".ssh")
    (home.path / "link").symlink_to(home.path / "elsewhere")
    sandbox = home.load()
    assert sandbox.allows(str(home.project)) and sandbox.allows(f"{home.project}/a")
    for outside in (home.path, home.project / "out", home.project / "../.ssh", f"{home.project}x", "/"):
        assert not sandbox.allows(str(outside)), outside
    assert "No such file" in home.run("cat ~/prj/out/id")
    sandbox = home.load('root = "~/link"')
    assert sandbox.allows(f"{home.path}/link/p") and sandbox.allows(f"{home.path}/elsewhere/p")
    assert home.run("ls ~/link ~/elsewhere").count("p\n") == 2


def test_environment_and_processes(home, monkeypatch):
    monkeypatch.setenv("SECRET_TOKEN", "x")
    monkeypatch.setenv("DBUS_SESSION_BUS_ADDRESS", "unix:path=/run/user/1000/bus")
    names = {line.split("=")[0] for line in home.run("env").splitlines()}
    assert "HOME" in names and not names & {"SECRET_TOKEN", "DBUS_SESSION_BUS_ADDRESS", "SSH_AUTH_SOCK"}
    assert str(os.getpid()) not in home.run("ls /proc").split()


@pytest.mark.skipif(landlock_version() < 6, reason="needs Linux 6.12")
def test_sockets_without_a_file(home):
    """Such as X11's, through which one can read what is typed."""
    connect = "import socket; s = socket.socket(socket.AF_UNIX); s.connect('\\0yond-test-%d'); print('connected')"
    with socket.socket(socket.AF_UNIX) as server:
        server.bind(f"\0yond-test-{os.getpid()}")
        server.listen()
        assert "connected" in subprocess.run([sys.executable, "-c", connect % os.getpid()], capture_output=True, text=True).stdout
        assert "PermissionError" in home.run(f'/usr/bin/python3 -c "{connect % os.getpid()}"')


@pytest.mark.parametrize(
    ("config", "problem"),
    [
        ("", "`root` has to be"),
        ('root = "~"', "yondd's own files"),
        ('root = "/"', "yondd's own files"),
        ('root = "~/.local"', "yondd's own files"),
        ('root = "~/.config/yondd"', "yondd's own files"),
        ('root = "~/.gemini"', "within your home"),
        ('root = "prj"', "has to start with"),
        ('root = "~/nothing"', "does not exist"),
        ('root = "~/prj/a/file"', "within your home"),
        ('root = "~/prj"\nread_only = ["~/sneaky"]', "yondd's own files"),
        ('root = "~/prj"\nread_only = "~/tools"', "a list"),
        ('root = "~/prj"\nreadonly = []', "unknown setting: readonly"),
        ('root = "~/prj"\npictures = ["~/.local"]', "yondd's own files"),
        ('root = "~/prj"\npictures = "~/tools"', "a list"),
        ("root = ", "config.toml"),
    ],
)
def test_mistakes(home, config, problem):
    (home.path / "sneaky").symlink_to(home.path / ".local/share")
    with pytest.raises(ConfigError, match=problem):
        home.load(config)


def test_the_check(home, monkeypatch):
    home.load().check()
    home.config.unlink()
    with pytest.raises(ConfigError) as failure:
        home.load()
    assert EXAMPLE in str(failure.value)
    monkeypatch.setenv("PATH", str(home.path))
    with pytest.raises(ConfigError, match="apt install bubblewrap"):
        home.load('root = "~/prj"').check()


async def test_sessions(home, daemon):
    """An agent in its sandbox, from start to stop, and what becomes of sessions elsewhere."""
    daemon.project = home.project
    old = {"cwd": str(home.path / "other"), "title": "Old", "history": [["agent_message_chunk", "old"]]}
    (home.path / "other").mkdir()
    (home.project / "agent.json").write_text(json.dumps({"starts": 0, "sessions": {"elsewhere": old, "here": old | {"cwd": str(home.project)}}}))
    sandbox = home.load(f'root = "~/prj"\nread_only = ["{BACKEND}"]')
    command = ["env", f"FAKE_AGENT_STATE={home.project}/agent.json", "/usr/bin/python3", str(BACKEND / "tests/fake_agent.py")]
    async with daemon.running(command, sandbox=sandbox), daemon.phone() as phone:
        session = (await phone.call("session/new", cwd=str(home.project)))["session"]["sessionId"]
        assert (await phone.prompt(session, "hello"))["result"]["stopReason"] == "end_turn"
        listed = {each["sessionId"] for each in (await phone.call("session/list"))["sessions"]}
        assert listed == {session, "here"}
        daemon.store.update_session("elsewhere", imported=1)
        daemon.hub._changed("elsewhere")
        below = (await phone.call("session/new", cwd="a"))["session"]
        assert (below["cwd"], below["_meta"]["folder"]) == (f"{home.project}/a", "a")
        folders = {each["sessionId"]: each["_meta"]["folder"] for each in (await phone.call("session/list"))["sessions"]}
        assert folders == {session: "", "here": "", below["sessionId"]: "a"}
        assert not [n for n in phone.notes if "elsewhere" in str(n)]
        daemon.store.update_session("elsewhere", imported=0)
        for wrong in ("../other", "nothing"):
            message = (await phone.error("session/new", cwd=wrong))["message"]
            assert "may not work" in message or message.endswith(": nothing")
        for error in (
            await phone.error("session/new", cwd=str(home.path / "other")),
            await phone.error("_yond/session/subscribe", sessionId="elsewhere"),
        ):
            assert f"may not work in {home.path}/other" in error["message"]
        pid = daemon.hub.agent._process.pid
    with pytest.raises(ProcessLookupError):
        os.kill(pid, 0)


def test_the_command(home):
    """Refuses to run without a configuration, and twice at once."""
    yondd = [sys.executable, "-m", "yondd.cli", "run", "--host", "127.0.0.1", "--port", "0", "--agent", "sleep 100"]
    environment = os.environ | {"YOND_HOME": str(home.data), "XDG_CONFIG_HOME": str(home.path / ".config")}
    environment["PYTHONPATH"] = str(BACKEND / "src")
    (home.data / "yondd.db").unlink()
    text = home.config.read_text()
    home.config.unlink()
    done = subprocess.run(yondd, env=environment, capture_output=True, text=True, timeout=10)
    assert done.returncode == os.EX_CONFIG and EXAMPLE in done.stderr
    home.config.write_text(text)
    first = subprocess.Popen(yondd, env=environment, stderr=subprocess.PIPE, text=True)
    try:
        seen = ""
        while "agent started" not in seen:
            line = first.stderr.readline()
            assert line, seen
            seen += line
        assert f"the agents may use {home.project}" in seen
        second = subprocess.run(yondd, env=environment, capture_output=True, text=True, timeout=10)
        assert second.returncode == 1 and "running already" in second.stderr
    finally:
        first.send_signal(signal.SIGTERM)
        first.communicate(timeout=10)
