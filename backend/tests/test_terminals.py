import subprocess

from yondd import hub
from yondd.terminals import open_sessions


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
