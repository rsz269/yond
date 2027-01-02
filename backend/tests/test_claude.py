"""Two agents at once, and what is different with Claude."""

import asyncio
import json
import os
import subprocess

from conftest import FAKE_AGENT

from yondd import claude
from yondd.agents import Profile
from yondd.hub import Hub, _Compactions, what_follows, without_repeats
from yondd.store import Store

LINE = {"type": "user", "uuid": "u1"}


class Claude:
    def __init__(self, path, **more):
        self.path, self.open, self.marks, self.version = path, set(), {}, 0
        self.profile = Profile(
            "claude", "Claude", [*FAKE_AGENT, "claude"], on_demand=True, terminals=lambda: set(self.open), marks=self.marks.get,
            version=lambda: self.version, reads=True, new={"mode": "accept-edits"}, default={"mode": "accept-edits"}, **more,
        )  # fmt: skip

    def state(self):
        file = self.path / "agent.json.claude"
        return json.loads(file.read_text()) if file.exists() else {"starts": 0, "sessions": {}}

    def write(self, session, cwd, *said):
        """As the claude in a terminal does."""
        state = self.state()
        state["sessions"][session] = {"cwd": str(cwd), "title": "Elsewhere", "history": [["user_message_chunk", each] for each in said]}
        (self.path / "agent.json.claude").write_text(json.dumps(state))
        self.marks[session] = str(said)
        self.version += 1


def texts(daemon, session):
    return [event["content"]["text"] for row in daemon.store.events(session, 0, -1) if "content" in (event := json.loads(row["data"]))]


async def test_side_by_side(daemon):
    claude = Claude(daemon.path)
    async with daemon.running(others=[claude.profile]), daemon.phone() as phone:
        await phone.until(lambda p: daemon.hub.agent.ready)
        assert (await phone.call("initialize"))["_meta"]["agents"] == [{"id": "agy", "name": "fake"}, {"id": "claude", "name": "Claude"}]
        first = (await phone.call("session/new", cwd=str(daemon.project)))["session"]
        assert first["_meta"]["agent"] == "fake" and claude.state()["starts"] == 0  # not before somebody wants it
        second = (await phone.call("session/new", cwd=str(daemon.project), agent="claude"))["session"]
        assert second["_meta"]["agent"] == "Claude" and second["sessionId"] == "c1"
        for session in (first, second):
            await phone.prompt(session["sessionId"], "hi")
            assert texts(daemon, session["sessionId"])[-1] == "hi"
        assert {each["_meta"]["agent"] for each in (await phone.call("session/list"))["sessions"]} == {"fake", "Claude"}
        assert (await phone.error("session/new", cwd=str(daemon.project), agent="other"))["code"] == -32602
        limits = (await phone.call("_yond/usage", sessionId="c1"))["limits"]
        assert [(each["kind"], each["remaining"]) for each in limits] == [("session", 88), ("week", 12)]

        # One that dies does not take the other along.
        waiting = phone.prompt(first["sessionId"], "wait")
        async with asyncio.timeout(5):
            while "waiting" not in texts(daemon, first["sessionId"]):
                await asyncio.sleep(0.01)
        await phone.prompt("c1", "crash")
        await phone.prompt("c1", "again")
        assert texts(daemon, "c1")[-1] == "again" and not waiting.done()
        await phone.call("session/cancel", sessionId=first["sessionId"])
        await waiting


async def test_it_runs_only_while_used(daemon):
    claude = Claude(daemon.path)
    async with daemon.running(others=[claude.profile], idle_after=0.2, ping_interval=0.05), daemon.phone() as phone:
        agent = daemon.hub.agents["claude"]
        await phone.call("session/new", cwd=str(daemon.project), agent="claude")
        waiting = phone.prompt("c1", "wait")
        await asyncio.sleep(0.5)
        assert agent.ready and not waiting.done()
        await phone.call("session/cancel", sessionId="c1")
        await waiting
        async with asyncio.timeout(5):
            while agent.ready or agent._process.returncode is None:
                await asyncio.sleep(0.02)
        assert daemon.hub.agent.ready
        assert (await phone.call("_yond/usage", sessionId="c1"))["limits"] == []  # which is no reason to start it
        await phone.prompt("c1", "back")
        assert texts(daemon, "c1")[-1] == "back" and claude.state()["starts"] == 2


async def test_signed_out(daemon):
    claude = Claude(daemon.path)
    async with daemon.running(others=[claude.profile]), daemon.phone() as phone:
        await phone.call("session/new", cwd=str(daemon.project), agent="claude")
        answer = await phone.prompt("c1", "sign in")
        assert "yondd login" in answer["result"]["error"]["message"]
        await phone.prompt("c1", "again")
        assert texts(daemon, "c1")[-1] == "again" and claude.state()["starts"] == 2


async def test_its_terminals(daemon):
    claude = Claude(daemon.path)
    claude.write("c9", daemon.project, "one")
    claude.open.add("c9")
    async with daemon.running(others=[claude.profile]), daemon.phone() as phone:
        found = (await phone.call("session/list"))["sessions"]
        assert [(each["sessionId"], each["title"], each["_meta"].get("terminal")) for each in found] == [("c9", "Elsewhere", True)]
        await phone.call("_yond/session/subscribe", sessionId="c9")
        assert texts(daemon, "c9") == ["one"]  # without opening it: that would write to it
        assert (await phone.raw("session/prompt", sessionId="c9", prompt=[{"type": "text", "text": "x"}]))["error"]["code"] == -32012
        options = (await phone.call("_yond/session/options", sessionId="c9"))["configOptions"]
        assert [each["id"] for each in options] == ["_yond/accept_all", "_yond/coalesce"]

        claude.open.clear()
        await phone.prompt("c9", "two")
        options = (await phone.call("_yond/session/options", sessionId="c9"))["configOptions"]
        assert next(each["currentValue"] for each in options if each["id"] == "mode") == "accept-edits"  # whatever its own settings say
        starts = claude.state()["starts"]
        claude.marks["c9"] = "more"  # somebody went on with it in a terminal
        await phone.call("_yond/session/refresh", sessionId="c9")
        await phone.prompt("c9", "three")
        assert claude.state()["starts"] == starts and claude.state()["reads"] == 2  # which needs no restart


async def test_answering_at_once(daemon):
    """Reading a long conversation takes seconds, and phones have most of it already."""
    claude = Claude(daemon.path)
    claude.write("c9", daemon.project, "one")
    async with daemon.running(others=[claude.profile]), daemon.phone() as phone:
        await phone.call("session/list")
        first = await phone.call("_yond/session/subscribe", sessionId="c9", atOnce=True)  # nothing to answer with yet
        assert first["session"]["_meta"]["lastSeq"] == 1
        claude.write("c9", daemon.project, "one", "two")
        assert (await phone.call("_yond/session/subscribe", sessionId="c9", after=1, atOnce=True))["session"]["_meta"]["lastSeq"] == 1
        await phone.until(lambda p: texts(daemon, "c9") == ["one", "two"] and p.updates("c9")[-1]["_meta"]["seq"] == 2)
        told = lambda p: [each["params"]["session"]["_meta"] for each in p.notes if each["method"] == "_yond/session/changed"]  # noqa: E731
        await phone.until(lambda p: told(p)[-1]["lastSeq"] == 2 and "updating" not in told(p)[-1])
        assert any(each.get("updating") for each in told(phone))


def test_what_follows():
    a, b, c, d = ({"n": n} for n in "abcd")
    assert what_follows([a, b, c], [b, c, d]) == [d]
    assert what_follows([a, b, c], [b, c]) == []
    assert what_follows([c], [a, b, c, d]) is None and what_follows([a, b], [b, c, d]) == [c, d]
    assert what_follows([b, a, b, a], [b, a, b, a, c]) == [c]
    assert what_follows([a, b, c], [b, d]) is None and what_follows([a, b], [c]) is None and what_follows([a], []) is None


def test_the_end_of_a_file(tmp_path):
    def line(uuid, **more):
        return json.dumps({"parentUuid": "x", "type": "user", "message": {"content": "hi"}, "cwd": "/first", "uuid": uuid} | more, separators=(",", ":")) + "\n"

    result = {"message": {"content": [{"type": "tool_result", "content": "x" * 9000}]}}
    compact = {
        "message": {"content": "This session is being continued from a previous conversation that ran out of context.\n\n" + "y" * 5000},
        "isCompactSummary": True,
    }
    lines = [
        line("1"), line("2"), line("3", type="assistant"), line("4"), line("5", **result), line("6", isMeta=True),
        line("6b", **compact), line("7", cwd="/later"), line("8", **result),
    ]  # fmt: skip
    file = tmp_path / "projects/p/abc.jsonl"
    file.parent.mkdir(parents=True)
    file.write_text("".join(lines))

    def end(mark):
        found = claude.write_end("abc", mark, tmp_path / "home", tmp_path / "projects")
        return found and ("".join(lines).index(found[0].read_text()) == len("".join(lines[: lines.index(line("2"))])), found[1], len(found[0].read_text().splitlines()))

    assert end("8") == (False, "/first", 6)  # from 4 on; the long compaction line did not count as a user prompt
    assert end("5") == (True, "/first", 8)
    assert end("3") is None  # that would be all of it
    assert end("nonsense") is None and claude.write_end("other", "8", tmp_path / "home", tmp_path / "projects") is None


async def test_reading_only_the_end(daemon, monkeypatch):
    claude = Claude(daemon.path, write_end=lambda *_: None)
    claude.write("c9", daemon.project, "one")
    end = []

    async def read_end(hub, session, got):
        got.updates += end
        known = [json.loads(event["data"]) for event in daemon.store.events("c9", 0, -1)]
        if (new := what_follows(known, end)) is None:
            return False
        daemon.store.append_all("c9", new)
        return True

    monkeypatch.setattr(Hub, "_import_end", read_end)
    async with daemon.running(others=[claude.profile]), daemon.phone() as phone:
        await phone.call("session/list")
        await phone.call("_yond/session/subscribe", sessionId="c9")
        said = [{"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": text}} for text in ("one", "two", "three")]
        claude.write("c9", daemon.project, "one", "two")
        end += said[:2]
        await phone.call("_yond/session/refresh", sessionId="c9")
        assert texts(daemon, "c9") == ["one", "two"] and claude.state().get("reads") == 1  # the first time
        claude.write("c9", daemon.project, "one", "other")
        end[:] = said[2:]  # does not fit
        await phone.call("_yond/session/refresh", sessionId="c9")
        assert texts(daemon, "c9") == ["one", "other"] and claude.state().get("reads") == 1 + 1


def test_repeats():
    def call(kind, id, **more):
        return {"sessionUpdate": kind, "toolCallId": id, **more}

    first = [call("tool_call", "a"), call("tool_call_update", "a", status="x"), {"sessionUpdate": "plan"}, call("tool_call", "b")]
    assert without_repeats([*first, *first[:2], call("tool_call_update", "a", status="y"), {"sessionUpdate": "plan"}]) == [
        *first, call("tool_call_update", "a", status="y"), {"sessionUpdate": "plan"},
    ]  # fmt: skip


async def test_what_it_no_longer_has(daemon):
    claude = Claude(daemon.path)
    claude.write("c8", daemon.project, "one")
    claude.write("c9", daemon.project, "one")
    async with daemon.running(others=[claude.profile]), daemon.phone() as phone:
        await phone.call("session/list")
        await phone.call("_yond/session/refresh", sessionId="c8")
        (daemon.path / "agent.json.claude").write_text(json.dumps({"starts": 1, "sessions": {}}))  # it deletes old ones
        await daemon.hub.agents["claude"].restart()
        claude.version += 1
        assert [each["sessionId"] for each in (await phone.call("session/list"))["sessions"]] == ["c8"]  # which we have


def test_open_sessions(tmp_path):
    start = open("/proc/self/stat").read().rsplit(")", 1)[1].split()[19]
    ended = subprocess.Popen(["true"])
    ended.wait()
    for name, about in {
        "1": {"pid": os.getpid(), "sessionId": "open", "procStart": start},
        "2": {"pid": os.getpid(), "sessionId": "another process", "procStart": "1"},
        "3": {"pid": ended.pid, "sessionId": "ended", "procStart": "1"},
        "4": {},
    }.items():
        (tmp_path / f"{name}.json").write_text(json.dumps(about))
    (tmp_path / "5.json").write_text("{")
    assert claude.open_sessions(tmp_path) == {"open"} and claude.open_sessions(tmp_path / "none") == set()


def test_fingerprint(tmp_path):
    file = tmp_path / "-p/a-1.jsonl"
    file.parent.mkdir()

    def mark(*lines):
        file.write_text("".join(json.dumps(line) + "\n" for line in lines))
        return claude.fingerprint("a-1", tmp_path)

    assert mark() is None and mark({"type": "mode"}) is None
    assert mark(LINE) == "u1" == mark(LINE, {"type": "mode"}, {"type": "system", "uuid": "x"}, {"type": "user", "uuid": "y", "isSidechain": True})
    assert mark(LINE, {"type": "assistant", "uuid": "u2", "text": "x" * 2_000_000}) == "u2"
    assert mark(LINE, {"type": "mode", "text": "x" * 2_000_000}) == "u1"
    with open(file, "a") as opened:
        opened.write('{"type":"assistant","uuid":"half')
    assert claude.fingerprint("a-1", tmp_path) == "u1"
    assert claude.fingerprint("../a", tmp_path) is None and claude.fingerprint("b", tmp_path) is None


COMPACT_TEXT = (
    "This session is being continued from a previous conversation that ran out of context. "
    "The summary below covers the earlier portion of the conversation.\n\n\n"
    "Summary:\n## 1. Primary Request\nFix the hair shader.\n\n"
    "If you need specific details from before compaction, read the full transcript at: /tmp/x.jsonl\n\n"
    "Continue the conversation from where it left off."
)


def test_compaction_updates():
    tracker = _Compactions()
    assert tracker.apply({"sessionUpdate": "compaction_update", "compactionId": "c1", "status": "in_progress"}) == {
        "sessionUpdate": "tool_call", "toolCallId": "c1", "title": "Compacting conversation", "kind": "think", "status": "in_progress",
    }  # fmt: skip
    assert tracker.apply({"sessionUpdate": "compaction_update", "compactionId": "c1", "status": "in_progress"}) is None
    assert tracker.apply({"sessionUpdate": "compaction_summary_chunk", "compactionId": "c1", "content": {"type": "text", "text": "Part 1. "}}) is None
    assert tracker.apply({"sessionUpdate": "compaction_summary_chunk", "compactionId": "c1", "content": {"type": "text", "text": "Part 2."}}) is None
    assert tracker.apply({"sessionUpdate": "compaction_update", "compactionId": "c1", "status": "completed"}) == {
        "sessionUpdate": "tool_call_update",
        "toolCallId": "c1",
        "title": "Compacted conversation",
        "kind": "think",
        "status": "completed",
        "content": [{"type": "content", "content": {"type": "text", "text": "Part 1. Part 2."}}],
    }
    # Duplicate terminal boundary without new text is ignored.
    assert tracker.apply({"sessionUpdate": "compaction_update", "compactionId": "c1", "status": "completed"}) is None

    # Replayed compaction (no prior in_progress) is emitted as a full tool_call.
    assert tracker.apply(
        {"sessionUpdate": "compaction_update", "compactionId": "r1", "status": "completed", "summary": [{"type": "text", "text": "Short summary"}]}
    ) == {
        "sessionUpdate": "tool_call",
        "toolCallId": "r1",
        "title": "Compacted conversation",
        "kind": "think",
        "status": "completed",
        "content": [{"type": "content", "content": {"type": "text", "text": "Short summary"}}],
    }

    assert tracker.apply({"sessionUpdate": "compaction_update", "compactionId": "f1", "status": "failed", "error": "Too short"}) == {
        "sessionUpdate": "tool_call",
        "toolCallId": "f1",
        "title": "Compaction failed",
        "kind": "think",
        "status": "failed",
        "content": [{"type": "content", "content": {"type": "text", "text": "Too short"}}],
    }
    assert tracker.apply({"sessionUpdate": "compaction_update", "compactionId": "x1", "status": "cancelled"}) == {
        "sessionUpdate": "tool_call", "toolCallId": "x1", "title": "Compaction cancelled", "kind": "think", "status": "failed",
    }  # fmt: skip


def test_compaction_from_user_message():
    msg = {"sessionUpdate": "user_message_chunk", "messageId": "m1", "content": {"type": "text", "text": COMPACT_TEXT}}
    assert claude.compaction_from_user_message(msg) == {
        "sessionUpdate": "tool_call",
        "toolCallId": "m1",
        "title": "Compacted conversation",
        "kind": "think",
        "status": "completed",
        "content": [{"type": "content", "content": {"type": "text", "text": "## 1. Primary Request\nFix the hair shader."}}],
    }
    # Without messageId: deterministic id.
    no_id = {"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": COMPACT_TEXT}}
    first, second = claude.compaction_from_user_message(no_id), claude.compaction_from_user_message(no_id)
    assert first == second and first["toolCallId"].startswith("compact-")

    # Unrecognized framing still collapses without leaking model-facing instructions.
    raw_odd = "This session is being continued from a previous conversation. Raw instructions."
    odd = {"sessionUpdate": "user_message_chunk", "messageId": "m2", "content": {"type": "text", "text": raw_odd}}
    assert claude.compaction_from_user_message(odd) == {
        "sessionUpdate": "tool_call", "toolCallId": "m2", "title": "Compacted conversation", "kind": "think", "status": "completed",
    }  # fmt: skip

    # Normal user messages (including quoting the preamble mid-message) stay untouched.
    assert claude.compaction_from_user_message({"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": "hi"}}) is None
    quoted = {"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": "Look:\n\n" + COMPACT_TEXT}}
    assert claude.compaction_from_user_message(quoted) is None
    assert claude.compaction_from_user_message({"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": COMPACT_TEXT}}) is None


async def test_migrates_stored_compactions_and_handles_live_updates(daemon):
    store = Store(daemon.path / "yondd.db")
    store.add_session("c1", str(daemon.project), "claude", imported=True)
    store.add_session("s1", str(daemon.project), "agy", imported=True)
    raw = {"sessionUpdate": "user_message_chunk", "messageId": "u9", "content": {"type": "text", "text": COMPACT_TEXT}}
    for sid in ("c1", "s1"):
        store.append(sid, {"sessionUpdate": "user_message_chunk", "content": {"type": "text", "text": "hello"}})
        store.append(sid, raw)
    store.db.close()

    claude_agent = Claude(daemon.path)
    async with daemon.running(others=[claude_agent.profile]):
        c1_events = [json.loads(r["data"]) for r in daemon.store.events("c1", 0, -1)]
        assert [e["sessionUpdate"] for e in c1_events] == ["_yond/history_replaced", "user_message_chunk", "tool_call"]
        assert c1_events[-1]["title"] == "Compacted conversation"
        assert c1_events[-1]["content"][0]["content"]["text"] == "## 1. Primary Request\nFix the hair shader."
        # Non-Claude sessions are not rewritten.
        s1_events = [json.loads(r["data"]) for r in daemon.store.events("s1", 0, -1)]
        assert [e["sessionUpdate"] for e in s1_events] == ["user_message_chunk", "user_message_chunk"]

        # Live compaction_update stream turns into tool_call -> tool_call_update.
        daemon.hub._on_update("c1", {"sessionUpdate": "compaction_update", "compactionId": "live1", "status": "in_progress"})
        chunk = {"sessionUpdate": "compaction_summary_chunk", "compactionId": "live1", "content": {"type": "text", "text": "Done."}}
        daemon.hub._on_update("c1", chunk)
        daemon.hub._on_update("c1", {"sessionUpdate": "compaction_update", "compactionId": "live1", "status": "completed"})
        daemon.hub._on_update("c1", {"sessionUpdate": "compaction_update", "compactionId": "live1", "status": "completed"})
        added = [json.loads(r["data"]) for r in daemon.store.events("c1", 0, -1)][-2:]
        assert [(e["sessionUpdate"], e["title"], e["status"]) for e in added] == [
            ("tool_call", "Compacting conversation", "in_progress"),
            ("tool_call_update", "Compacted conversation", "completed"),
        ]
        assert added[-1]["content"][0]["content"]["text"] == "Done."


def test_background_shells(tmp_path):
    projects = tmp_path / "projects"
    proj = projects / "-home-robert-prj-navia"
    proj.mkdir(parents=True)
    sid = "8dfaebd0-addf-4c13-b775-5ceaa1e57e1d"
    file = proj / f"{sid}.jsonl"

    lines = [
        # Old background shell before current process started (should be ignored when since_ms is set)
        json.dumps({
            "type": "user",
            "timestamp": "2027-01-01T10:00:00.000Z",
            "message": {"role": "user", "content": [{"type": "tool_result", "content": "Command running in background with ID: bold11111. Output is being written to: /tmp/x"}]},
        }),
        # Two shells started after process started
        json.dumps({
            "type": "user",
            "timestamp": "2027-01-02T13:59:17.558Z",
            "message": {"role": "user", "content": [{"type": "tool_result", "content": "Command running in background with ID: b1zz1tnjl. Output..."}]},
        }),
        json.dumps({
            "type": "user",
            "timestamp": "2027-01-02T13:59:18.000Z",
            "message": {"role": "user", "content": [{"type": "tool_result", "content": "Command running in background with ID: bx8x5ek3g. Output..."}]},
        }),
    ]
    file.write_text("\n".join(lines) + "\n")

    # 2027-01-02T12:00:00Z in ms
    since_ms = 1798891200000
    assert claude.background_shells(sid, since_ms=since_ms, projects=projects) == 2
    assert claude.background_shells(sid, since_ms=None, projects=projects) == 3

    # One finishes via <task-notification>
    lines.append(json.dumps({
        "type": "queue-operation",
        "operation": "enqueue",
        "timestamp": "2027-01-02T14:34:53.549Z",
        "content": "<task-notification>\n<task-id>b1zz1tnjl</task-id>\n<status>completed</status>\n</task-notification>",
    }))
    file.write_text("\n".join(lines) + "\n")
    assert claude.background_shells(sid, since_ms=since_ms, projects=projects) == 1

    # Second stopped via TaskStop
    lines.append(json.dumps({
        "type": "assistant",
        "timestamp": "2027-01-02T14:35:00.000Z",
        "message": {"role": "assistant", "content": [{"type": "tool_use", "name": "TaskStop", "input": {"task_id": "bx8x5ek3g"}}]},
    }))
    file.write_text("\n".join(lines) + "\n")
    assert claude.background_shells(sid, since_ms=since_ms, projects=projects) == 0
