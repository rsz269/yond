"""
Claude Code, through claude-agent-acp.

It keeps each conversation in a file, `~/.claude/projects/FOLDER/ID.jsonl`. We share these with the `claude` in
terminals, but not its login: Claude Code renews that under locks that do not reach into our sandbox, and if two did so
at once, both could end up logged out. So ours has a login of its own; see `yondd login`.
"""

import hashlib
import json
import mmap
import os
import re
import shutil
from datetime import datetime, timezone
from pathlib import Path

from .sandbox import ConfigError, Home, Sandbox

ADAPTER = "node_modules/.bin/claude-agent-acp"
READ_SIZE = 256 * 1024
MAX_HEAD = 4 * 1024 * 1024
MAX_LINE_HEAD = 4096
END_PROMPTS = 2  # from how many before on
CWD = re.compile(rb'"cwd":("(?:[^"\\]|\\.)*")')
_COMPACT_HEAD = re.compile(r"^\s*This session is being continued from a previous conversation", re.IGNORECASE)
_COMPACT_PREAMBLES = (
    re.compile(
        r"^\s*This session is being continued from a previous conversation that ran out of context\. "
        r"The summary below covers the earlier portion of the conversation\.\r?\n\s*"
        r"(?:<system-reminder>[\s\S]*?</system-reminder>\s*)?(?:Summary:[ \t]*\r?\n)?"
    ),
    re.compile(r"^\s*This session is being continued from a previous conversation[^\n]*\n(?:[\s\S]*?\n)?Summary:[ \t]*\r?\n"),
)
_COMPACT_TRAILERS = (
    re.compile(r"\n+If you need specific details from before compaction[\s\S]*$"),
    re.compile(r"\n+(?:Please )?[Cc]ontinue the conversation from where it left (?:it )?off[\s\S]*$"),
)
_BG_STARTED = re.compile(r"Command running in background with ID:\s*([A-Za-z0-9_-]+)")
_BG_ENDED = re.compile(r"<task-id>([A-Za-z0-9_-]+)</task-id>")
_SHELLS_CACHE: dict[tuple[str, int, int, int | None], int] = {}


def folder() -> Path:
    return Path.home() / ".claude"


def find_program() -> Path:
    """The installed `claude`. Updates put another one in its place."""
    found = shutil.which("claude") or shutil.which(Path.home() / ".local/bin/claude")
    if not found:
        raise ConfigError("There is no `claude`")
    return Path(found).resolve()


def home() -> Home:
    """What it gets of the user's home folder. Its settings are also those of the `claude` in terminals."""
    program = find_program()
    settings = ("settings.json", "CLAUDE.md", "agents", "commands", "output-styles", "plugins", "rules", "skills")
    return Home(
        name="claude",
        state=(".claude/projects",),
        settings=tuple(f".claude/{name}" for name in settings),
        hidden=hidden_projects,
        programs=(program,),
        environment={"CLAUDE_CODE_EXECUTABLE": str(program), "DISABLE_AUTOUPDATER": "1"},
    )


def end_home() -> Home:
    """For one that only reads what `write_end` has written, and so gets nothing else."""
    program = find_program()
    return Home(name="claude-end", programs=(program,), environment={"CLAUDE_CODE_EXECUTABLE": str(program), "DISABLE_AUTOUPDATER": "1"})


def write_end(id: str, mark: str, home: Path, projects: Path | None = None) -> tuple[Path, str | None] | None:
    """
    Puts the end of a conversation into another home folder, as a conversation there: from a little before the message
    `mark` on. The adapter always reads all of a file, and these can have gigabytes. Returns the new file and the folder
    the conversation was started in, or None if that is not possible or not worth it.
    """
    file = _file(id, projects or folder() / "projects")
    if not file or not file.stat().st_size:
        return None
    with open(file, "rb") as opened, mmap.mmap(opened.fileno(), 0, access=mmap.ACCESS_READ) as data:
        start = data.rfind(f'"uuid":"{mark}"'.encode())
        prompts = 0
        while start > 0 and prompts < END_PROMPTS:
            start = data.rfind(b"\n", 0, start - 1) + 1
            prompts += _is_prompt(data[start : start + MAX_LINE_HEAD].split(b"\n", 1)[0])
        if start <= 0:
            return None
        target = home / ".claude/projects/end" / file.name
        target.parent.mkdir(parents=True, exist_ok=True)
        with open(target, "wb") as out:
            while piece := data[start : start + 16 * 1024 * 1024]:
                out.write(piece)
                start += len(piece)
        found = CWD.search(data[:MAX_HEAD])
    return target, json.loads(found[1]) if found else None


def _is_prompt(line: bytes) -> bool:
    """Whether the user has said this, as far as its beginning tells."""
    return b'"type":"user"' in line and not any(
        each in line
        for each in (
            b'"tool_result"',
            b'"isSidechain":true',
            b'"isMeta":true',
            b'"isCompactSummary":true',
            b"This session is being continued from a previous conversation",
        )
    )


def compaction_from_user_message(update: dict) -> dict | None:
    """Turns a persisted Claude compaction summary (which looks like a user message) into a collapsed tool call."""
    if update.get("sessionUpdate") != "user_message_chunk":
        return None
    text = (update.get("content") or {}).get("text")
    if not isinstance(text, str) or not _COMPACT_HEAD.match(text):
        return None
    summary = ""
    for pattern in _COMPACT_PREAMBLES:
        if found := pattern.match(text):
            summary = text[found.end() :]
            for trailer in _COMPACT_TRAILERS:
                summary = trailer.sub("", summary)
            summary = summary.strip()
            break
    cid = update.get("messageId") or f"compact-{hashlib.sha256(text.encode()).hexdigest()[:12]}"
    call: dict = {"sessionUpdate": "tool_call", "toolCallId": cid, "title": "Compacted conversation", "kind": "think", "status": "completed"}
    if summary:
        call["content"] = [{"type": "content", "content": {"type": "text", "text": summary}}]
    return call


def hidden_projects(sandbox: Sandbox, projects: Path | None = None) -> list[Path]:
    """The folders with conversations from where the agent may not work."""
    root = re.sub(r"[^A-Za-z0-9]", "-", str(sandbox.root))  # how Claude Code names them
    try:
        folders = [each for each in (projects or folder() / "projects").iterdir() if each.is_dir()]
    except OSError:
        return []
    return [each for each in folders if not (sandbox.allows(cwd) if (cwd := _cwd(each)) else each.name == root or each.name.startswith(f"{root}-"))]


def _cwd(project: Path) -> str | None:
    """Where the conversations in this folder were started. Its name does not tell for sure."""
    for file in project.glob("*.jsonl"):
        try:
            with open(file, "rb") as opened:
                if found := CWD.search(opened.read(MAX_HEAD)):
                    return json.loads(found[1])
        except OSError, ValueError:
            continue
    return None


def _open_session_starts(sessions: Path | None = None) -> dict[str, int | None]:
    """Each running `claude` says in a file which conversation it has and when it started. Ours does so elsewhere."""
    found: dict[str, int | None] = {}
    for file in (sessions or folder() / "sessions").glob("*.json"):
        try:
            about = json.loads(file.read_text())
            # Its number may since have gone to another process, but not with the same start.
            started = Path("/proc", str(int(about["pid"])), "stat").read_text().rsplit(")", 1)[1].split()[19]
            if started == str(about.get("procStart", started)):
                since = about.get("startedAt")
                found[about["sessionId"]] = int(since) if isinstance(since, int | float) else None
        except OSError, ValueError, KeyError, TypeError, IndexError:
            continue
    return found


def open_sessions(sessions: Path | None = None) -> set[str]:
    """Each running `claude` says in a file which conversation it has. Ours does so elsewhere."""
    return set(_open_session_starts(sessions))


def background_shells(id: str, since_ms: int | None = None, projects: Path | None = None) -> int:
    """How many background shells started since `since_ms` are still running in this Claude conversation."""
    file = _file(id, projects or folder() / "projects")
    if not file:
        return 0
    try:
        st = file.stat()
    except OSError:
        return 0
    key = (str(file), st.st_mtime_ns, st.st_size, since_ms)
    if key in _SHELLS_CACHE:
        return _SHELLS_CACHE[key]
    since_iso = (
        datetime.fromtimestamp(since_ms / 1000, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"
        if since_ms is not None
        else None
    )
    running: set[str] = set()
    try:
        with open(file, "rb") as opened:
            for line in opened:
                has_start = b"Command running in background with ID:" in line
                has_end = b"<task-notification>" in line and b"<task-id>" in line
                has_stop = b'"TaskStop"' in line
                if not (has_start or has_end or has_stop):
                    continue
                try:
                    record = json.loads(line)
                except ValueError:
                    continue
                if has_start:
                    ts = record.get("timestamp")
                    if since_iso and isinstance(ts, str) and ts < since_iso:
                        continue
                    content = (record.get("message") or {}).get("content")
                    if isinstance(content, list):
                        for block in content:
                            if isinstance(block, dict) and block.get("type") == "tool_result":
                                text = block.get("content")
                                if isinstance(text, str):
                                    for m in _BG_STARTED.finditer(text):
                                        running.add(m.group(1))
                if has_end:
                    text = record.get("content")
                    if not isinstance(text, str):
                        msg_content = (record.get("message") or {}).get("content")
                        text = msg_content if isinstance(msg_content, str) else ""
                    for m in _BG_ENDED.finditer(text):
                        running.discard(m.group(1))
                if has_stop:
                    content = (record.get("message") or {}).get("content")
                    if isinstance(content, list):
                        for block in content:
                            if isinstance(block, dict) and block.get("type") == "tool_use" and block.get("name") == "TaskStop":
                                tid = (block.get("input") or {}).get("task_id")
                                if isinstance(tid, str):
                                    running.discard(tid)
    except OSError:
        return 0
    if len(_SHELLS_CACHE) > 64:
        _SHELLS_CACHE.clear()
    count = len(running)
    _SHELLS_CACHE[key] = count
    return count


def running_shells(sessions: Path | None = None, projects: Path | None = None) -> dict[str, int]:
    """For each open terminal Claude session with live background shells, how many are running."""
    found: dict[str, int] = {}
    for sid, since_ms in _open_session_starts(sessions).items():
        if count := background_shells(sid, since_ms=since_ms, projects=projects):
            found[sid] = count
    return found


def fingerprint(id: str, projects: Path | None = None) -> str | None:
    """The id of the last message. Not the file's size or time: merely opening a conversation adds other things to it."""
    file = _file(id, projects or folder() / "projects")
    if not file:
        return None
    try:
        with open(file, "rb") as opened:
            end = opened.seek(0, os.SEEK_END)
            size = READ_SIZE
            while True:
                start = max(0, end - size)
                opened.seek(start)
                lines = opened.read(end - start).split(b"\n")
                for line in reversed(lines if start == 0 else lines[1:]):
                    if mark := _message_id(line):
                        return mark
                if start == 0:
                    return None
                size *= 4
    except OSError:
        return None


def _message_id(line: bytes) -> str | None:
    if b'"uuid"' not in line:
        return None
    try:
        record = json.loads(line)
    except ValueError:  # it is being written
        return None
    return record.get("uuid") if record.get("type") in ("user", "assistant") and not record.get("isSidechain") else None


def _file(id: str, projects: Path) -> Path | None:
    return next(projects.glob(f"*/{id}.jsonl"), None) if re.fullmatch(r"[A-Za-z0-9-]+", id) else None


def version(projects: Path | None = None) -> tuple:
    """Changes whenever something about the conversations may have."""
    return tuple(sorted((str(file), file.stat().st_mtime_ns) for file in (projects or folder() / "projects").glob("*/*.jsonl") if file.exists()))


def limits(status: dict) -> list[dict]:
    """From the adapter's `quota/status`: of the plan, what all models share."""
    kinds = {"five_hour": "session", "seven_day": "week"}
    return [
        {"kind": kinds[meter["meterId"]], "remaining": max(0, round(100 - meter["usedPercent"])), "resetsAt": meter.get("resetsAt")}
        for pool in status.get("pools", [])
        if pool.get("poolId") == "plan"
        for meter in pool.get("meters", [])
        if meter.get("meterId") in kinds and "usedPercent" in meter
    ]
