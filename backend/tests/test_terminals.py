import json
import sqlite3
import subprocess

from conftest import Phone

from yondd import hub, rpc
from yondd.store import Store
from yondd.terminals import fingerprint, open_sessions


def test_locks(tmp_path):
    assert open_sessions(tmp_path / "nothing") == set()
    for name in ("open", "closed"):
        (tmp_path / f"{name}.lock").touch()
    assert open_sessions(tmp_path) == set()
    holder = subprocess.Popen(["flock", tmp_path / "open.lock", "sh", "-c", "echo; read x"], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    holder.stdout.readline()
    assert open_sessions(tmp_path) == {"open"}
    holder.communicate(b"\n")
    assert open_sessions(tmp_path) == set()


async def test_clients_are_told(daemon, monkeypatch):
    monkeypatch.setattr(hub, "TERMINALS_CHECK", 0.01)
    terminals = set()
    async with daemon.running(terminals=lambda: set(terminals)), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]

        def last(p):
            return [n["params"]["session"]["_meta"].get("terminal") for n in p.notes if n["method"] == "_yond/session/changed"][-1:]

        terminals |= {id, "unknown"}
        await phone.until(lambda p: last(p) == [True])
        [listed] = (await phone.call("session/list"))["sessions"]
        assert listed["_meta"]["terminal"] is True
        terminals.clear()
        await phone.until(lambda p: last(p) == [None])
        assert not [n for n in phone.notes if n["method"] == "_yond/session/deleted"]


def test_fingerprints(tmp_path):
    assert fingerprint("a", tmp_path) is None and fingerprint("../a", tmp_path) is None
    db = sqlite3.connect(tmp_path / "a.db", autocommit=True)
    assert fingerprint("a", tmp_path) is None
    db.execute("CREATE TABLE steps (idx integer, step_type integer, metadata blob)")
    assert fingerprint("a", tmp_path) is None
    seen = set()
    for change in ("INSERT INTO steps VALUES (0, 14, x'01')", "INSERT INTO steps VALUES (1, 15, x'02')", "UPDATE steps SET metadata = x'03' WHERE idx = 1"):
        db.execute(change)
        seen.add(fingerprint("a", tmp_path))
        assert fingerprint("a", tmp_path) in seen
    assert len(seen) == 3 and None not in seen
    db.close()


class Terminal:
    """Somebody who goes on with a session behind the daemon's back."""

    def __init__(self, daemon):
        self.daemon, self.open = daemon, set()
        self.options = {"terminals": lambda: set(self.open), "marks": self.mark}

    def _history(self, id):
        return json.loads(self.daemon.state.read_text())["sessions"][id]["history"]

    def mark(self, id):
        return json.dumps(self._history(id)) if self._history(id) else None

    def say(self, id, text):
        state = json.loads(self.daemon.state.read_text())
        state["sessions"][id]["history"] += [["user_message_chunk", text], ["agent_message_chunk", f"answer to {text}"]]
        self.daemon.state.write_text(json.dumps(state))


def said(phone: Phone, id: str) -> list[str]:
    """What a client shows."""
    texts = []
    for each in phone.updates(id):
        if each["update"]["sessionUpdate"] == "_yond/history_replaced":
            texts = []
        elif "content" in each["update"]:
            texts.append(each["update"]["content"]["text"])
    return texts


HELLO = ["hello", "you ", "said ", "hello"]


async def test_reading_along_and_going_on(daemon, monkeypatch):
    monkeypatch.setattr(hub, "TERMINALS_CHECK", 0.01)
    terminal = Terminal(daemon)
    async with daemon.running(**terminal.options), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.call("_yond/session/subscribe", sessionId=id)
        await phone.prompt(id, "hello", messageId="m1")
        await phone.until(lambda p: said(p, id) == HELLO)

        terminal.open.add(id)
        terminal.say(id, "one")
        refused = await phone.raw("session/prompt", sessionId=id, prompt=[{"type": "text", "text": "x"}])
        assert refused["error"]["code"] == rpc.IN_USE and "open in a terminal" in refused["error"]["message"]
        # A message that did arrive, and is sent again because the connection was lost, is no error.
        assert "result" in await phone.raw("session/prompt", sessionId=id, messageId="m1", prompt=[{"type": "text", "text": "hello"}])
        assert said(phone, id) == HELLO

        await phone.call("_yond/session/refresh", sessionId=id)
        await phone.until(lambda p: said(p, id) == [*HELLO, "one", "answer to one"])
        before = len(phone.updates(id))
        await phone.call("_yond/session/refresh", sessionId=id)  # nothing new, nothing sent
        terminal.say(id, "two")
        terminal.open.clear()  # and now all by itself
        await phone.until(lambda p: said(p, id)[-2:] == ["two", "answer to two"])
        assert len(phone.updates(id)) == before + 2  # only what is new

        pid = daemon.hub.agent._process.pid
        await phone.prompt(id, "more")
        await phone.until(lambda p: said(p, id)[-4:] == ["more", "you ", "said ", "more"])
        assert daemon.hub.agent._process.pid != pid  # the old one did not know of it
        saved = [text for _, text in terminal._history(id)]
        assert saved == said(phone, id) and {"one", "two", "more"} < set(saved)
        pid = daemon.hub.agent._process.pid
        await phone.prompt(id, "again")
        assert daemon.hub.agent._process.pid == pid
        seqs = [each["_meta"]["seq"] for each in phone.updates(id)]
        assert seqs == sorted(set(seqs))


async def test_changes_while_the_daemon_was_away(daemon):
    terminal = Terminal(daemon)
    async with daemon.running(**terminal.options), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.prompt(id, "hello")
        last = daemon.store.last_seq(id)
    async with daemon.running(**terminal.options), daemon.phone() as phone:  # nothing has changed
        assert (await phone.call("_yond/session/subscribe", sessionId=id, after=last))["session"]["_meta"]["lastSeq"] == last
    terminal.say(id, "one")
    async with daemon.running(**terminal.options), daemon.phone() as phone:
        await phone.call("_yond/session/subscribe", sessionId=id, after=last)
        await phone.until(lambda p: said(p, id) == [*HELLO, "one", "answer to one"])


async def test_no_restart_while_another_session_works(daemon):
    terminal = Terminal(daemon)
    async with daemon.running(**terminal.options), daemon.phone() as phone:
        one, other = [(await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"] for _ in range(2)]
        await phone.prompt(one, "hello")
        await phone.call("_yond/session/subscribe", sessionId=other)
        working = phone.prompt(other, "wait")
        await phone.update(other, "agent_message_chunk")
        terminal.say(one, "one")
        assert "working on another" in (await phone.raw("session/prompt", sessionId=one, prompt=[{"type": "text", "text": "x"}]))["error"]["message"]
        await phone.call("session/cancel", sessionId=other)
        assert (await working)["result"]["stopReason"] == "cancelled"


def test_an_older_store(tmp_path):
    store = Store(tmp_path / "db")
    store.add_session("a", "/p", "agy", imported=True)
    store.db.execute("ALTER TABLE sessions DROP COLUMN mark")
    store.db.close()
    for _ in range(2):
        store = Store(tmp_path / "db")
        assert store.session("a")["mark"] is None
        store.db.close()


async def test_a_question_outlives_new_history(daemon):
    """One from the background, after the turn has ended. The agent's own history does not have it."""
    terminal = Terminal(daemon)
    async with daemon.running(**terminal.options), daemon.phone() as phone:
        id = (await phone.call("session/new", cwd=str(daemon.project)))["session"]["sessionId"]
        await phone.prompt(id, "ask later")
        await phone.until(lambda p: daemon.hub.summary(id)["_meta"]["pendingPermissions"] == 1)
        terminal.say(id, "one")
        await phone.call("_yond/session/subscribe", sessionId=id)
        await phone.until(lambda p: "answer to one" in said(p, id))
        kinds = [each["update"]["sessionUpdate"] for each in phone.updates(id)]
        assert "_yond/history_replaced" in kinds
        request = await phone.update(id, "_yond/permission_requested")
        assert kinds.count("_yond/permission_requested") == 1
        await phone.call("_yond/permission/answer", sessionId=id, requestId=request["requestId"], optionId="yes")
        await phone.update(id, "_yond/permission_resolved")
        await phone.until(lambda p: '"optionId": "yes"' in said(p, id)[-1])
