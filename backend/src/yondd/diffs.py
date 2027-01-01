"""
Makes edits small. Agents send a file as it was and as it is, however little has changed, and a phone would have to
store all that and go through it each time it opens the session.
"""

from collections import Counter
from difflib import SequenceMatcher

CONTEXT = 3  # unchanged lines to keep around a change
MAX_PAIRS = 1_000_000  # of equal lines; with more, looking for what stayed between changes takes too long


def compact(update: dict) -> dict:
    """
    An update in which each diff of an existing file is replaced by one for each place where it has changed, with
    `_meta: {oldLine, newLine}`, the numbers of their first lines. What is said twice goes. Everything else stays as it is.
    """
    if "rawOutput" in update and not isinstance(update["rawOutput"], dict):  # says the same as `content`
        update = {name: value for name, value in update.items() if name != "rawOutput"}
    if "claudeCode" in (update.get("_meta") or {}):
        update = _without_repetition(update)
    if update.get("sessionUpdate") == "usage_update":
        return {name: update[name] for name in ("sessionUpdate", "used", "size") if name in update}
    content = update.get("content")
    if isinstance(content, list) and any(_can_shrink(item) for item in content):
        return update | {"content": [part for item in content for part in (_parts(item) if _can_shrink(item) else [item])]}
    call = update.get("toolCall")
    if isinstance(call, dict):
        return update | {"toolCall": compact(call)}
    return update


def _without_repetition(update: dict) -> dict:
    """Claude's tool calls also have its own account of them, and what it writes both as input and as a diff."""
    update = update | {"_meta": {name: value for name, value in update["_meta"].items() if name != "claudeCode"}}
    given = update.get("rawInput")
    if isinstance(given, dict):
        update["rawInput"] = {name: value for name, value in given.items() if name not in ("content", "old_string", "new_string", "edits")}
        if isinstance(update.get("content"), list):  # until there is output, that is what the command is for
            about = {"type": "content", "content": {"type": "text", "text": given.get("description")}}
            update["content"] = [item for item in update["content"] if item != about]
    return update


def _can_shrink(item) -> bool:
    return (
        isinstance(item, dict)
        and item.get("type") == "diff"
        and isinstance(item.get("oldText"), str)
        and isinstance(item.get("newText"), str)
        and "oldLine" not in (item.get("_meta") or {})
    )


def _parts(item: dict) -> list[dict]:
    old, new = item["oldText"].split("\n"), item["newText"].split("\n")
    shorter = min(len(old), len(new))
    head = 0
    while head < shorter and old[head] == new[head]:
        head += 1
    tail = 0
    while tail < shorter - head and old[-1 - tail] == new[-1 - tail]:
        tail += 1
    return [
        item | {"oldText": "\n".join(old[a:b]), "newText": "\n".join(new[c:d]), "_meta": (item.get("_meta") or {}) | {"oldLine": a + 1, "newLine": c + 1}}
        for a, b, c, d in _places(old, new, head, tail)
    ]


def _places(old: list[str], new: list[str], head: int, tail: int) -> list[tuple[int, int, int, int]]:
    """Where they differ: old[a:b] has become new[c:d], with the context."""
    a, c = max(0, head - CONTEXT), max(0, head - CONTEXT)
    b, d = min(len(old), len(old) - tail + CONTEXT), min(len(new), len(new) - tail + CONTEXT)
    counts = Counter(new[c:d])
    popular = (d - c) // 100 + 1  # SequenceMatcher leaves those out, if there are 200 lines or more
    if sum(count for line in old[a:b] if (count := counts[line]) <= popular or d - c < 200) > MAX_PAIRS:
        return [(a, b, c, d)]
    groups = SequenceMatcher(None, old[a:b], new[c:d]).get_grouped_opcodes(CONTEXT)
    places = [(a + group[0][1], a + group[-1][2], c + group[0][3], c + group[-1][4]) for group in groups]
    return places or [(0, 0, 0, 0)]
