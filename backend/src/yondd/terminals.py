"""Which conversations are open in an `agy` in a terminal. It holds a lock for each, until it closes or dies."""

import os
from pathlib import Path

PRESENCE = Path.home() / ".gemini/antigravity-cli/presence"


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
