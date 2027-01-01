"""
What an `agy` in a terminal does with the conversations that we have too.

Each agy keeps a conversation in memory once it has it, and saves over what others have added to it since. So only one
may go on with it at a time, and whoever does so next has to read it anew, in a new process.
"""

import hashlib
import os
import re
import sqlite3
from contextlib import closing
from pathlib import Path

AGY = Path.home() / ".gemini/antigravity-cli"
PRESENCE = AGY / "presence"  # has a lock for each conversation, held until the terminal closes or dies
CONVERSATIONS = AGY / "conversations"


def open_sessions(presence: Path = PRESENCE) -> set[str]:
    """Only looks at who holds the locks: trying to take one could get in the way of an agy that is starting."""
    try:
        with open("/proc/locks") as locks:
            lines = [line.split() for line in locks]
        # 1: FLOCK ADVISORY WRITE 1485995 103:02:12345 0 EOF; those that wait for a lock have an arrow in second place
        held = {int(words[5].rsplit(":", 1)[1]) for words in lines if words[1] == "FLOCK"}
        with os.scandir(presence) as files:
            return {file.name.removesuffix(".lock") for file in files if file.inode() in held}
    except OSError:  # no such agy, or not Linux
        return set()


def fingerprint(id: str, conversations: Path = CONVERSATIONS) -> str | None:
    """Of what has been said so far: how much, and what came last. None if that is nothing, or not to be found."""
    file = conversations / f"{id}.db"
    if file.parent != conversations or not file.exists():
        return None
    try:
        with closing(sqlite3.connect(f"{file.as_uri()}?mode=ro", uri=True, timeout=1)) as db:
            count = db.execute("SELECT count(*) FROM steps").fetchone()[0]
            last = db.execute("SELECT idx, step_type, metadata FROM steps ORDER BY idx DESC LIMIT 1").fetchone()
    except sqlite3.Error:  # another version's
        return None
    return f"{count}:{hashlib.sha256(repr(last).encode()).hexdigest()[:16]}" if last else None


def agent_folder(id: str) -> list[Path]:
    """Where `agy` keeps the pictures of this session that it gets or makes."""
    return [AGY / "brain" / id] if re.fullmatch(r"[A-Za-z0-9-]+", id) else []
