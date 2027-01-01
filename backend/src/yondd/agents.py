"""The agents that we know, and how they differ."""

from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path

from . import claude, terminals
from .sandbox import AGY_HOME, Home


@dataclass(frozen=True)
class Profile:
    id: str
    name: str | None  # what people call it; None to have it say so itself
    command: list[str]
    home: Callable[[], Home] = lambda: AGY_HOME
    on_demand: bool = False  # runs only while it is used
    # What its programs in terminals do with the conversations that we have too: see `terminals`.
    terminals: Callable[[], set[str]] = lambda: set()
    marks: Callable[[str], str | None] = lambda id: None
    folder: Callable[[str], list[Path]] = lambda id: []  # where it keeps the pictures of a session
    version: Callable[[], object] | None = None  # changes when its list of sessions may have
    # Whether it can tell what a session holds without opening it, and looks anew whenever it opens one.
    reads: bool = False
    new: dict[str, str] = field(default_factory=dict)  # the settings that new sessions start with, if it has them
    default: dict[str, str] = field(default_factory=dict)  # those of all sessions, where nothing else was chosen


def agy(command: list[str]) -> Profile:
    return Profile(
        "agy",
        "Antigravity" if Path(command[0]).name == "agy" else None,
        command,
        terminals=terminals.open_sessions,
        marks=terminals.fingerprint,
        folder=terminals.agent_folder,
        new={"mode": "accept-edits"},
    )


def claude_code(adapter: Path) -> Profile:
    edits = {"mode": "acceptEdits"}  # or what the user's settings say, which can be to ask for nothing
    return Profile(
        "claude",
        "Claude",
        [str(adapter / claude.ADAPTER)],
        home=claude.home,
        on_demand=True,
        terminals=claude.open_sessions,
        marks=claude.fingerprint,
        version=claude.version,
        reads=True,
        new=edits,
        default=edits,
    )
