"""How much of the user's quota is left, as agy's `/usage` tells it. It answers by itself, without a model."""

import re
import time
from datetime import UTC, datetime

COMMAND = "/usage"
GROUP = re.compile(r"- \*\*(.+?)\*\*")
LIMIT = re.compile(r"\s+- (.+?) Remaining: (\d+)%(?: \(resets (\d{4}-\d\d-\d\d \d\d:\d\d) (\S+)\))?")
KINDS = {"Five Hour Limit": "session", "Weekly Limit": "week"}


def supported(agent_info: dict) -> bool:
    """To another agent, the command could be a prompt like any other."""
    return "antigravity" in (agent_info.get("agentCapabilities", {}).get("_meta") or {})


def parse(text: str) -> dict[str, list[dict]]:
    """The limits of each group of models, by the group's name."""
    groups: dict[str, list[dict]] = {}
    limits: list[dict] = []
    for line in text.splitlines():
        if found := GROUP.match(line):
            limits = groups.setdefault(found[1], [])
        elif (found := LIMIT.match(line)) and found[1] in KINDS:
            limits.append({"kind": KINDS[found[1]], "remaining": int(found[2]), "resetsAt": _utc(found[3], found[4])})
    return groups


def of_model(groups: dict[str, list[dict]], model: str) -> list[dict]:
    """`gemini-4-neon-high` is one of the "Gemini Models"."""
    family = model.split("-")[0].lower()
    return next((limits for name, limits in groups.items() if family and family in name.lower()), [])


def _utc(local: str | None, zone: str | None) -> str | None:
    if local is None or zone not in time.tzname:
        return None
    return datetime.strptime(local, "%Y-%m-%d %H:%M").astimezone(UTC).strftime("%Y-%m-%dT%H:%M:%SZ")
