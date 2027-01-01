"""
Replaces the running yondd with the one that is installed now, without the agents noticing: in the same process (execve),
which so stays their parent, with the pipes to them left open. What we know of them goes along in a file in memory.
"""

import asyncio
import json
import logging
import os
import signal
import sys
from pathlib import Path

log = logging.getLogger("yondd.handover")

VERSION = 1  # of what goes along; to be raised when an older or newer yondd would misunderstand it
VARIABLE = "YONDD_HANDOVER"
CHECK_TIMEOUT = 60.0


def _program() -> list[str]:
    """How we were started, without the arguments."""
    return [sys.executable, *sys.orig_argv[1 : len(sys.orig_argv) - len(sys.argv) + 1]]


async def check() -> int | None:
    """Whether the installed yondd would start, with the configuration as it is now: its VERSION, or None."""
    environment = {name: value for name, value in os.environ.items() if name != VARIABLE}
    process = await asyncio.create_subprocess_exec(
        *_program(), "check", stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE, env=environment
    )
    try:
        out, err = await asyncio.wait_for(process.communicate(), CHECK_TIMEOUT)
        if process.returncode == 0:
            return int(out.split()[-1])
        problem = err.decode(errors="replace").strip()
    except TimeoutError:
        process.kill()
        problem = "it takes too long"
    except ValueError, IndexError:
        problem = "it does not say what it understands"
    log.error("staying with the running yondd, since the installed one does not work: %s", problem)
    return None


def _files(state: dict) -> list[int]:
    """What stays open: the pipes, and the web client's port, which an agent could otherwise take in between."""
    web = state.get("web")
    return [*(pipe for agent in state["agents"].values() for pipe in agent["pipes"]), *([] if web is None else [web])]


def replace(state: dict | None) -> None:
    """Does not return, unless it fails. Nothing may happen between taking the state and this."""
    os.environ.pop(VARIABLE, None)
    if state is not None:
        memory = os.memfd_create("yondd-handover", 0)
        with open(memory, "w", closefd=False) as file:
            json.dump({"version": VERSION, **state}, file)
        os.environ[VARIABLE] = str(memory)
        for file in _files(state):
            os.set_inheritable(file, True)
    signal.signal(signal.SIGHUP, signal.SIG_IGN)  # the new one would die of another before it listens for them
    sys.stderr.flush()
    try:
        os.execv(sys.executable, [*_program(), *sys.argv[1:]])
    except OSError as exc:
        log.error("could not start the installed yondd: %s", exc)


def received() -> dict | None:
    """What the yondd before us has left, if there was one in this process."""
    if not (name := os.environ.pop(VARIABLE, None)):
        return None
    with open(int(name)) as file:
        file.seek(0)
        state = json.load(file)
    for file in _files(state):
        os.set_inheritable(file, False)
    return state


async def is_restarting() -> bool:
    """Whether systemd stops us only to start us again. Then there is time to let the agents finish."""
    try:
        unit = Path(Path("/proc/self/cgroup").read_text().strip().rsplit(":", 1)[1]).name
        if not unit.endswith(".service") or "INVOCATION_ID" not in os.environ:
            return False
        process = await asyncio.create_subprocess_exec(
            "systemctl", "--user", "list-jobs", "--no-legend", "--plain", unit, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL
        )
        out, _ = await asyncio.wait_for(process.communicate(), 5)
        return any(unit in line.split() and "restart" in line.split() for line in out.decode().splitlines())
    except OSError, TimeoutError, IndexError:
        return False
